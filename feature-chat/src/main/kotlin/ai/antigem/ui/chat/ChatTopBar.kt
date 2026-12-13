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
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.animateFloatAsState
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
    onSaveCurrentScroll: () -> Unit,
    conversationBackStack: List<String>,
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
        Brush.verticalGradient(
            colors = if (isDark) {
                listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.07f))
            } else {
                listOf(
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f),
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.13f)
                )
            }
        )
    )
    val topControlShadow = if (isDark) 4.dp else 5.dp
    val reducedMotion = AgclioDesign.reducedMotion
    var showAgentDropdown by remember { mutableStateOf(false) }
    var showWorkspaceDropdown by remember { mutableStateOf(false) }
    var centerCapsuleExpanded by remember { mutableStateOf(false) }
    val hudT = (contextHudState?.progress?.value ?: 0f).coerceIn(0f, 1f)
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
    val hudSideAlpha = (1f - hudT * 2.2f).coerceIn(0f, 1f)
    val hudSideScale = 1f - 0.28f * (hudT * 1.6f).coerceIn(0f, 1f)
    val sideChromeAlpha = menuSideAlpha * hudSideAlpha
    val sideChromeScale = menuSideScale * hudSideScale
    val sideShiftPx = with(androidx.compose.ui.platform.LocalDensity.current) { 14.dp.toPx() } * hudT
    val capsuleVisualAlpha = if (hudT > 0.004f) 0f else 1f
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
                        ?: if (usesAppProject) selectProjectLabel else "未设置工作区"
                }
            } else remember(currentConv?.workspaceUri, isChatStarted, currentConv?.cloudProjectId, cloudProjects, cloudLabel, workspaceLabel, outsideLabel, selectProjectLabel) {
                val convUri = currentConv?.workspaceUri
                if (currentConv?.isCloud == true) {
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
            val navStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsState()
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
            val activeKey = activeAgent.name
            val activeAgentLabel = when {
                activeCustomAcp != null -> activeCustomAcp.name
                isPaseoChat && ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) == null -> "Paseo"
                else -> ai.antigem.domain.model.AgentNames.chat(activeAgent)
            }


            val recentWorkspaces = remember(conversations, currentConv?.workspaceUri) {
                val paths = linkedSetOf<String>()
                currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                conversations.forEach { c ->
                    c.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                }
                paths.take(6).map { p -> p to (File(p).name.ifBlank { p }) }
            }
            val currentWorkspacePath = currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/').orEmpty()

            val handlePickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = { agent ->
                if (agent == ai.antigem.domain.model.AgentKind.DSH && agent !in enabledAgents && dshAcpProvider != null) {
                    if (dshAcpProvider.id != currentConv?.acpProvider) {
                        if (isChatStarted) {
                            onSaveCurrentScroll()
                            onClearConversationBackStack()
                        }
                        viewModel.startNewAcpChat(dshAcpProvider)
                    }
                } else if (agent != activeAgent || isPaseoChat || activeCustomAcp != null || promotedAcpAgent != null) {
                    if (isChatStarted || activeCustomAcp != null || promotedAcpAgent != null) {
                        onSaveCurrentScroll()
                        onClearConversationBackStack()
                    }
                    // One owner transition via the ViewModel, even for an empty DSH session.
                    onPickAgent(agent)
                }
            }
            val handlePickCustomAcp: (ai.antigem.data.agent.acp.AcpProvider) -> Unit = { provider ->
                if (provider.id != activeCustomAcp?.id) {
                    if (isChatStarted) {
                        onSaveCurrentScroll()
                        onClearConversationBackStack()
                    }
                    viewModel.startNewAcpChat(provider)
                }
            }

            // A stable shared anchor for every session-statistics entry and navigation style.
            Box(Modifier.fillMaxWidth().graphicsLayer { alpha = capsuleVisualAlpha }, contentAlignment = Alignment.Center) {
                if (navStyle == ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE) {
                    ChatTopBarCollapsibleCapsule(
                        currentConv = currentConv,
                        isPaseoChat = isPaseoChat,
                        orderedAgents = orderedAgents,
                        activeAgent = activeAgent,
                        activeKey = activeKey,
                        activeAgentLabel = activeAgentLabel,
                        enabledCustomAcp = enabledCustomAcp,
                        activeCustomAcp = activeCustomAcp,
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
                        onCapsuleExpandedChange = { centerCapsuleExpanded = it },
                        contextHudState = contextHudState,
                        onPullDownContextHudStart = {
                            showAgentDropdown = false
                            showWorkspaceDropdown = false
                        },
                    )
                } else if (navStyle == ai.antigem.data.preferences.ChatNavStyle.GESTURE_SWIPE_CAPSULE) {
                    ChatTopBarGestureSwipeCapsule(
                        currentConv = currentConv,
                        isPaseoChat = isPaseoChat,
                        isDark = isDark,
                        orderedAgents = orderedAgents,
                        activeAgent = activeAgent,
                        activeAgentLabel = activeAgentLabel,
                        enabledCustomAcp = enabledCustomAcp,
                        activeCustomAcp = activeCustomAcp,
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
                } else {
                    ChatTopBarFloatingTitle(
                        context = context,
                        viewModel = viewModel,
                        currentConv = currentConv,
                        isPaseoChat = isPaseoChat,
                        paseoDraft = paseoDraft,
                        displayedProjectName = displayedProjectName,
                        orderedAgents = orderedAgents,
                        activeAgent = activeAgent,
                        activeAgentLabel = activeAgentLabel,
                        enabledCustomAcp = enabledCustomAcp,
                        activeCustomAcp = activeCustomAcp,
                        recentWorkspaces = recentWorkspaces,
                        currentWorkspacePath = currentWorkspacePath,
                        agentEntries = agentEntries,
                        showAgentDropdown = showAgentDropdown,
                        onShowAgentDropdownChange = { showAgentDropdown = it },
                        showWorkspaceDropdown = showWorkspaceDropdown,
                        onShowWorkspaceDropdownChange = { showWorkspaceDropdown = it },
                        showStatusDot = showStatusDot,
                        statusMenuOpen = statusMenuOpen,
                        onStatusMenuOpenChange = { statusMenuOpen = it },
                        longPressOpensModel = longPressOpensModel,
                        onPickAgent = handlePickAgent,
                        onPickCustomAcp = handlePickCustomAcp,
                        onOpenAcpSettings = onOpenAcpSettings,
                        onOpenProjectPicker = onOpenProjectPicker,
                        onOpenPaseoWorkspaceDialog = onOpenPaseoWorkspaceDialog,
                        onOpenChatTelemetry = onOpenChatTelemetry,
                        onDismissSessionStats = onDismissSessionStats,
                        onOpenModelPicker = onOpenModelPicker,
                        onOpenLocalServerOutput = onOpenLocalServerOutput,
                        contextHudState = contextHudState,
                        onPullDownContextHudStart = {
                            showAgentDropdown = false
                            showWorkspaceDropdown = false
                        },
                    )
                }
                val canCompactContext = currentConv != null && messages.isNotEmpty() &&
                    !currentConv.readOnly && !isPaseoChat &&
                    (currentConv.agent == ai.antigem.domain.model.AgentKind.CODEX ||
                        currentConv.agent == ai.antigem.domain.model.AgentKind.CLAUDE ||
                        currentConv.agent == ai.antigem.domain.model.AgentKind.DSH)
                val activeModelId = contextState.modelId?.takeIf { it.isNotBlank() }
                    ?: currentConv?.modelId?.takeIf { it.isNotBlank() }
                if (contextHudState != null) {
                    contextHudState.agentLabel = activeAgentLabel
                    contextHudState.activeAgent = activeAgent
                    contextHudState.activeCustomAcp = activeCustomAcp
                    contextHudState.isPaseoChat = isPaseoChat
                    contextHudState.paseoProvider = currentConv?.paseoProvider
                    contextHudState.modelId = activeModelId
                    contextHudState.projectName = displayedProjectName
                    contextHudState.contextState = contextState
                    contextHudState.canCompact = canCompactContext
                    contextHudState.onCompact = { viewModel.sendMessage("/compact") }
                    contextHudState.onOpenModelPicker = {
                        onDismissSessionStats()
                        onOpenModelPicker()
                    }
                    contextHudState.onOpenTelemetry = onOpenChatTelemetry
                }
                if (sessionStatsOpen) {
                    ChatTopBarSessionStatsSheet(
                        viewModel = viewModel,
                        currentConv = currentConv,
                        messages = messages,
                        isPaseoChat = isPaseoChat,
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
                        onSaveCurrentScroll()
                        onClearConversationBackStack()
                        viewModel.selectConversation(id)
                    }
                }
            ) { openRecent ->
                DsCircleIconButton(
                    icon = if (conversationBackStack.isNotEmpty()) DsRoundedIcons.Back else DsRoundedIcons.Menu,
                    contentDescription = if (conversationBackStack.isNotEmpty()) {
                        stringResource(R.string.agent_approval_panel_back)
                    } else {
                        stringResource(R.string.chat_screen_open_drawer)
                    },
                    onClick = {
                        if (conversationBackStack.isNotEmpty()) onNavigateBackConversation()
                        else scope.launch { drawerState.open() }
                    },
                    modifier = Modifier
                        .padding(start = 12.dp, end = 6.dp)
                        .graphicsLayer {
                            alpha = sideChromeAlpha
                            scaleX = sideChromeScale
                            scaleY = sideChromeScale
                            translationX = -sideShiftPx
                        },
                    containerColor = topControlBase,
                    border = topControlBorder,
                    shadowElevation = topControlShadow,
                    separatedSurface = true,
                    onLongClick = openRecent,
                    longClickLabel = stringResource(R.string.agclio_gesture_recent)
                )
            }
        },
        actions = {
            Row(
                modifier = Modifier
                    .padding(end = 12.dp)
                    .graphicsLayer {
                        alpha = sideChromeAlpha
                        scaleX = sideChromeScale
                        scaleY = sideChromeScale
                        translationX = sideShiftPx
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Add,
                    contentDescription = stringResource(R.string.chat_screen_new_chat),
                    onClick = {
                        onSaveCurrentScroll()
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
