package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import ai.antigem.navigation.rememberAppPredictiveBackProgress
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsClearMaterialBackdrop
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.DsOverscrollActionContainer
import ai.antigem.ui.designsystem.DsOverscrollActionEdge
import ai.antigem.ui.designsystem.DsOverlayVisibility
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.animatedProgress
import ai.antigem.ui.designsystem.dsDockCollapseLowerLayer
import ai.antigem.ui.designsystem.dsEdgeMaterial
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.rememberDsScrollDockCollapseState
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatHistoryDrawer(
    drawerState: DrawerState,
    conversations: List<Conversation>,
    currentConversationId: String?,
    runStates: Map<String, AgentRunSnapshot> = emptyMap(),
    activeInstances: List<ai.antigem.data.remote.AgyActiveInstance> = emptyList(),
    isLoading: Boolean = false,
    hasReceivedInitialSync: Boolean = false,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState = ai.antigem.data.remote.SystemConnectionState.Offline,
    errorMessage: String? = null,
    isStreaming: Boolean = false,
    groupByWorkspace: Boolean = false,
    /** Archive view: only archived chats are listed (otherwise only the others). */
    showArchived: Boolean = false,
    onToggleShowArchived: (Boolean) -> Unit = {},
    onRetry: () -> Unit = {},
    onSelectConversation: (String) -> Unit,
    onNewChat: () -> Unit,
    onDeleteConversation: (String) -> Unit,
    onForkConversation: (String) -> Unit = {},
    onHandoffConversation: (Conversation) -> Unit = {},
    onOpenUnifiedHistory: (() -> Unit)? = null,
    canForkAcp: (String) -> Boolean = { false },
    onTerminateInstance: (String) -> Unit = {},
    onSearchQueryChange: (String) -> Unit = {},
    onOpenSettings: () -> Unit,
    isOpen: Boolean = false,
    /** Antigravity runs: its hub start-up and first sync drive the list's loading states. */
    agyEnabled: Boolean = true,
    claudeActions: ClaudeDrawerActions? = null,
    enabledAgents: Set<AgentKind> = emptySet(),
    modifier: Modifier = Modifier,
    onClose: () -> Unit = {},
    onAccounts: () -> Unit = {},
    onProjects: () -> Unit = {},
    onOpenProjectInstructions: ((String) -> Unit)? = null,
    onTerminal: () -> Unit = {},
    onFiles: (() -> Unit)? = null,
    paseoEnabled: Boolean = true,
    paseoAgents: List<Conversation> = emptyList(),
    paseoConnected: Boolean = false,
    paseoDirectoryReady: Boolean = false,
    paseoError: String? = null,
    onRefreshTeams: () -> Unit = {},
    onOpenPaseoSettings: () -> Unit = {},
    onNewTeamChat: () -> Unit = {},
    connectedAcpIds: Set<String> = emptySet(),
    unavailableNativeAgents: Set<AgentKind> = emptySet(),
    openCodeChildWaits: Map<String, AgentRunPhase> = emptyMap(),
    showExitConfirmDialog: Boolean = false,
    onDismissExit: () -> Unit = {}
) {
    var drawerSheetWidthPx by remember { mutableIntStateOf(0) }
    val drawerVisible by rememberHistoryDrawerVisible(drawerState, isOpen, drawerSheetWidthPx)
    var searchQuery by remember { mutableStateOf("") }
    var advancedQuery by remember { mutableStateOf<String?>(null) }
    var searchActive by remember { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    var workbenchOpen by remember { mutableStateOf(false) }
    var quickChatsExpanded by remember { mutableStateOf(false) }
    var showProjectsTab by remember(groupByWorkspace) { mutableStateOf(groupByWorkspace) }
    var expandedWorkspaceKeys by remember { mutableStateOf(setOf<String>()) }
    var otherDirsExpanded by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val dismissKeyboard: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    LaunchedEffect(drawerVisible) {
        if (!drawerVisible) {
            dismissKeyboard()
            searchActive = false
            workbenchOpen = false
            if (searchQuery.isNotEmpty()) {
                searchQuery = ""
                onSearchQueryChange("")
            }
            advancedQuery = null
        }
    }
    var instanceToTerminate by remember {
        mutableStateOf<Pair<ai.antigem.data.remote.AgyActiveInstance, String>?>(null)
    }
    var conversationToDelete by remember { mutableStateOf<Conversation?>(null) }
    var isInitialGracePeriod by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(3500)
        isInitialGracePeriod = false
    }
    val context = LocalContext.current
    remember { ai.antigem.data.preferences.PinnedChats.init(context) }
    val pinnedIds by ai.antigem.data.preferences.PinnedChats.ids.collectAsState()

    var teamsOnly by remember { mutableStateOf(false) }
    var selectedTeamId by remember { mutableStateOf<String?>(null) }
    val teams = remember(paseoAgents) { buildPaseoTeams(paseoAgents) }
    val selectedTeam = teams.firstOrNull { it.root.id == selectedTeamId }
    LaunchedEffect(teamsOnly) { if (!teamsOnly) selectedTeamId = null }
    LaunchedEffect(paseoEnabled) { if (!paseoEnabled) { teamsOnly = false; selectedTeamId = null } }

    val acpProviders by remember(context) { AcpPreferences.get(context).providers }.collectAsState()
    val filterAgents = remember(enabledAgents, conversations, acpProviders) {
        historyDrawerAgentFilters(enabledAgents, conversations, acpProviders)
    }
    var agentFilterKey by remember { mutableStateOf<String?>(null) }
    val agentFilter = filterAgents.firstOrNull { it?.key == agentFilterKey }
    fun selectAgent(filter: HistoryDrawerAgentFilter?) { agentFilterKey = filter?.key }
    LaunchedEffect(agentFilterKey, agentFilter, showArchived) {
        if (agentFilter == null) agentFilterKey = null
        quickChatsExpanded = false
    }

    val archivedIds = remember(conversations) {
        val byId = conversations.associateBy { it.id }
        fun isArchived(c: Conversation): Boolean {
            var cur: Conversation? = c
            var hops = 0
            while (cur != null && hops++ < 32) {
                if (cur.archived) return true
                val p = cur.parentConversationId
                if (p == null || p == cur.id) return false
                cur = byId[p]
            }
            return false
        }
        byId.values.filter(::isArchived).map { it.id }.toSet()
    }
    // Counting, filtering and the All route use one archive projection.
    val visibleConversations = remember(conversations, archivedIds, showArchived) {
        conversations.filter { (it.id in archivedIds) == showArchived }
    }
    val conversationCounts = remember(visibleConversations, filterAgents) {
        filterAgents.associateWith { filter ->
            if (filter == null) visibleConversations.size else visibleConversations.count(filter::matches)
        }
    }
    val currentPage = rememberHistoryDrawerPage(
        visibleConversations, agentFilter, searchQuery, pinnedIds, showProjectsTab,
        drawerVisible, showArchived, teamsOnly, currentConversationId
    )
    var expandedParentIds by remember { mutableStateOf(setOf<String>()) }

    var workspaceHistory by remember(drawerVisible, groupByWorkspace, showArchived, teamsOnly) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var renderedWorkspaceHistory by remember(drawerVisible, groupByWorkspace, showArchived, teamsOnly) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var detailEnterGeneration by remember(drawerVisible, groupByWorkspace, showArchived, teamsOnly) {
        mutableIntStateOf(0)
    }
    val detailProgress = remember(drawerVisible, groupByWorkspace, showArchived, teamsOnly) {
        HistoryDetailMotion()
    }
    LaunchedEffect(currentConversationId, currentPage.selectedAncestors) {
        expandedParentIds = expandedParentIds + currentPage.selectedAncestors
    }
    var workspaceDetails by remember(drawerVisible) { mutableStateOf<Triple<String, String, String?>?>(null) }

    val searching = searchQuery.isNotBlank()

    val instancesByConversation = remember(activeInstances) {
        buildMap {
            for (instance in activeInstances) {
                if (instance.conversationId !in this) put(instance.conversationId, instance)
            }
        }
    }
    val historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit = { item, showAgentLogo ->
        val conv = item.conv
        val isSelected = conv.id == currentConversationId
        val activeInst = instancesByConversation[conv.id]
        val phase = runStates[conv.id]?.phase?.takeUnless { it == AgentRunPhase.IDLE }
        val isActivelyRunning = phase?.isActive
            ?: (conv.isRunning && (systemConnectionState.isHubOnline || conv.agent != AgentKind.AGY))
        val isScheduledOrBackground = phase == null && systemConnectionState.isHubOnline &&
            !isActivelyRunning && (conv.notFullyIdle || conv.hasActivity || activeInst != null)

        ChatHistoryItemRow(
            conv = conv,
            showAgentLogo = showAgentLogo,
            isSelected = isSelected,
            activeInst = activeInst,
            isActivelyRunning = isActivelyRunning,
            isScheduledOrBackground = isScheduledOrBackground,
            depth = item.depth,
            displayName = if (item.depth > 0) conv.subagentRole?.takeIf { it.isNotBlank() }
                ?: conv.title else conv.title,
            subagents = item.subagents,
            isSubagentsExpanded = item.isExpanded,
            onToggleSubagents = if (item.subagents.isNotEmpty()) {
                {
                    expandedParentIds =
                        if (item.isExpanded) expandedParentIds - conv.id else expandedParentIds + conv.id
                }
            } else null,
            onSelectConversation = {
                dismissKeyboard()
                onSelectConversation(conv.id)
            },
            onForkConversation = onForkConversation,
            onHandoffConversation = onHandoffConversation,
            canFork = conv.acpProvider == null || canForkAcp(conv.id),
            onRequestDelete = { conversationToDelete = it },
            isPinned = item.depth == 0 && conv.id in pinnedIds,
            onTogglePin = if (item.depth == 0) {
                { ai.antigem.data.preferences.PinnedChats.setPinned(conv.id, conv.id !in pinnedIds) }
            } else null,
            claudeActions = claudeActions,
            onTerminateInstance = { inst, title ->
                instanceToTerminate = inst to title
            }
        )
    }


    val reducedMotionForTransition = AgclioDesign.reducedMotion
    LaunchedEffect(workspaceHistory, detailProgress, reducedMotionForTransition) {
        val target = workspaceHistory
        if (target != null) {
            if (renderedWorkspaceHistory != target) detailEnterGeneration++
            renderedWorkspaceHistory = target
            detailProgress.show(reducedMotionForTransition)
        } else if (renderedWorkspaceHistory != null) {
            detailProgress.hide(reducedMotionForTransition)
            renderedWorkspaceHistory = null
        }
    }
    LaunchedEffect(searchActive) {
        if (searchActive) {
            workbenchOpen = false
            if (workspaceHistory != null) workspaceHistory = null
        }
    }

    ChatHistoryDrawerDialogs(
        workspaceDetails = workspaceDetails,
        onDismissWorkspaceDetails = { workspaceDetails = null },
        onOpenProjectInstructions = onOpenProjectInstructions,
        instanceToTerminate = instanceToTerminate,
        onTerminateInstance = onTerminateInstance,
        onDismissTerminateInstance = { instanceToTerminate = null },
        showExitConfirmDialog = showExitConfirmDialog,
        onDismissExit = onDismissExit,
        conversationToDelete = conversationToDelete,
        onDeleteConversation = onDeleteConversation,
        onDismissDeleteConversation = { conversationToDelete = null }
    )

    BackHandler(enabled = isOpen && searchActive) {
        dismissKeyboard()
        searchActive = false
        searchQuery = ""
        advancedQuery = null
        onSearchQueryChange("")
    }
    BackHandler(enabled = isOpen && !searchActive && workbenchOpen) {
        workbenchOpen = false
    }
    BackHandler(enabled = isOpen && !searchActive && !workbenchOpen && teamsOnly) {
        if (selectedTeamId != null) selectedTeamId = null else teamsOnly = false
    }
    BackHandler(enabled = isOpen && !searchActive && !workbenchOpen && !teamsOnly && showArchived && workspaceHistory == null) {
        onToggleShowArchived(false)
    }
    fun finishDetail() {
        renderedWorkspaceHistory = null
        workspaceHistory = null
        detailProgress.reset()
    }
    val detailBack = rememberAppPredictiveBackProgress(
        enabled = isOpen && drawerState.isOpen && !searchActive && !teamsOnly && workspaceHistory != null,
        holdOffscreenAfterCommit = true,
        routeKey = workspaceHistory?.first ?: Unit,
    ) { finishDetail() }

    val colors = MaterialTheme.colorScheme
    val canvas = dsGroupedCanvasColor()
    val card = dsGroupedCardColor()

    ModalDrawerSheet(
        modifier = modifier.fillMaxWidth().onSizeChanged { drawerSheetWidthPx = it.width },
        drawerShape = RectangleShape,
        drawerContainerColor = canvas,
        drawerContentColor = colors.onBackground,
        drawerTonalElevation = 0.dp,
        windowInsets = DrawerDefaults.windowInsets.only(WindowInsetsSides.Horizontal)
    ) {
        MaterialTheme(colorScheme = colors) {
            DsMaterialHost(enabled = drawerVisible, sourceFill = canvas) {
                Box(Modifier.fillMaxSize().imePadding()) {
                    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                    val reducedMotion = AgclioDesign.reducedMotion
                    val density = LocalDensity.current
                    val haptic = LocalHapticFeedback.current
                    val topBarHeight = AgclioDesign.sizes.topBarCircleButton + 16.dp
                    val topBarVisible = renderedWorkspaceHistory == null && workspaceHistory == null
                    val topEdgeHeight by animateDpAsState(
                        targetValue = if (topBarVisible) statusBarTop + topBarHeight else statusBarTop + 10.dp,
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
                        label = "drawer_v5_top_edge_height"
                    )
                    val bottomFadeHeight = 82.dp
                    val navigationBottom = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)
                    val visibleNavigationHeight = navigationBottom.exclude(WindowInsets.ime)
                        .asPaddingValues().calculateBottomPadding()
                    val bottomEdgeHeight = bottomFadeHeight + visibleNavigationHeight
                    val bottomControlInsets = Modifier.windowInsetsPadding(navigationBottom)

                    val isEngineConnecting = agyEnabled && (
                        systemConnectionState.status == ai.antigem.data.remote.SystemStatus.STARTING ||
                            systemConnectionState.status == ai.antigem.data.remote.SystemStatus.ACQUIRING_CSRF ||
                            (systemConnectionState.status == ai.antigem.data.remote.SystemStatus.OFFLINE && isInitialGracePeriod)
                        ) && conversations.isEmpty()
                    val drawerDockLocked = searchActive || !drawerVisible || !topBarVisible
                    val drawerDockCollapse = rememberDsScrollDockCollapseState(lockedExpanded = drawerDockLocked)
                    val drawerDockCollapseProgress by drawerDockCollapse.animatedProgress(lockedExpanded = drawerDockLocked)


                    val latestFilterAgents by rememberUpdatedState(filterAgents)
                    val latestAgentFilter by rememberUpdatedState(agentFilter)
                    val latestCanSwipeEngines by rememberUpdatedState(
                        filterAgents.size > 1 && !teamsOnly && topBarVisible && !searchActive
                    )
                    val edgeGuardPx = remember(density) { with(density) { 24.dp.toPx() } }
                    val engineSwipeThresholdPx = remember(density) { with(density) { 56.dp.toPx() } }

                    val drawerSourceModifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(drawerDockCollapse.connection)
                        .dsMaterialSource(drawerVisible)

                    DsClearMaterialBackdrop {
                        Box(modifier = drawerSourceModifier) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        val scale = if (reducedMotion) 1f else
                                            detailProgress.backgroundScale(detailBack.foregroundTravel)
                                        scaleX = scale
                                        scaleY = scale
                                    }
                            ) {
                                AnimatedContent(
                                    targetState = agentFilter,
                                    transitionSpec = {
                                        val oldIdx = filterAgents.indexOf(initialState).coerceAtLeast(0)
                                        val newIdx = filterAgents.indexOf(targetState).coerceAtLeast(0)
                                        val direction = if (newIdx >= oldIdx) 1 else -1
                                        AppMotion.Transitions.tickerSlide(
                                            horizontal = true,
                                            direction = direction,
                                            reducedMotion = reducedMotion,
                                        ) using SizeTransform(clip = false)
                                    },
                                    label = "drawer_v5_engine_page_swap",
                                ) { activeAgent ->
                                    val page = run {
                                        rememberHistoryDrawerPage(
                                            visibleConversations, activeAgent, searchQuery, pinnedIds, showProjectsTab,
                                            drawerVisible, showArchived, teamsOnly, currentConversationId
                                        )
                                    }
                                    val visibleExpandedParents = if (searching) {
                                        expandedParentIds + page.subagentsByParent.keys
                                    } else expandedParentIds
                                    val agyCanSync = agyEnabled &&
                                        (activeAgent == null || activeAgent.native == AgentKind.AGY) &&
                                        systemConnectionState.status == ai.antigem.data.remote.SystemStatus.READY
                                    val showSkeleton =
                                        (isLoading || (agyCanSync && !hasReceivedInitialSync)) && conversations.isEmpty() && errorMessage.isNullOrBlank()

                                    val viewState = when {
                                        isEngineConnecting -> "engine_warming"
                                        showSkeleton -> "loading"
                                        !errorMessage.isNullOrBlank() && page.filtered.isEmpty() -> "error"
                                        page.filtered.isEmpty() -> "empty"
                                        else -> "content"
                                    }
                                    val runTargets = remember(
                                        page.scopedConversations, currentConversationId, runStates,
                                        connectedAcpIds, unavailableNativeAgents, systemConnectionState.isHubOnline,
                                        paseoEnabled, paseoConnected, openCodeChildWaits
                                    ) {
                                        historyDrawerRunTargets(
                                            page.scopedConversations, currentConversationId, runStates,
                                            connectedAcpIds,
                                            if (systemConnectionState.isHubOnline) unavailableNativeAgents else unavailableNativeAgents + AgentKind.AGY,
                                            paseoEnabled && paseoConnected, openCodeChildWaits
                                        )
                                    }
                                    val runningIds = remember(runTargets) {
                                        runTargets.map { it.conversation.id }.toSet()
                                    }

                                    val selectedAgentIndex = filterAgents.indexOfFirst { it?.key == activeAgent?.key }.coerceAtLeast(0)
                                    val pageListState = remember(activeAgent, showArchived, teamsOnly) { LazyListState() }
                                    LaunchedEffect(drawerVisible, searchQuery, groupByWorkspace, pageListState) {
                                        if (drawerVisible && pageListState.firstVisibleItemIndex > 0) {
                                            pageListState.scrollToItem(0)
                                        }
                                    }
                                    LaunchedEffect(pageListState) {
                                        androidx.compose.runtime.snapshotFlow {
                                            pageListState.firstVisibleItemIndex == 0 && pageListState.firstVisibleItemScrollOffset == 0
                                        }.collect { atTop ->
                                            if (atTop && activeAgent?.key == latestAgentFilter?.key) drawerDockCollapse.expand()
                                        }
                                    }
                                    LazyColumn(
                                        state = pageListState,
                                        contentPadding = PaddingValues(
                                            top = statusBarTop + topBarHeight,
                                            bottom = bottomEdgeHeight + 16.dp
                                        ),
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(horizontal = 16.dp)
                                    ) {
                                        item("v5-workbench") {
                                            ChatHistoryV5WorkbenchCard(
                                                expanded = workbenchOpen && !searchActive,
                                                paseoEnabled = paseoEnabled,
                                                teamsOnly = teamsOnly,
                                                showArchived = showArchived,
                                                onProjects = {
                                                    workbenchOpen = false
                                                    dismissKeyboard()
                                                    searchActive = false
                                                    onProjects()
                                                },
                                                onTerminal = {
                                                    workbenchOpen = false
                                                    dismissKeyboard()
                                                    onTerminal()
                                                },
                                                onFiles = onFiles?.let { openFiles ->
                                                    {
                                                        workbenchOpen = false
                                                        dismissKeyboard()
                                                        openFiles()
                                                    }
                                                },
                                                onToggleTeams = {
                                                    workbenchOpen = false
                                                    dismissKeyboard()
                                                    selectAgent(null)
                                                    teamsOnly = !teamsOnly
                                                    selectedTeamId = null
                                                    if (teamsOnly) onRefreshTeams()
                                                    if (showArchived) onToggleShowArchived(false)
                                                },
                                                onOpenUnifiedHistory = onOpenUnifiedHistory?.let { openUnified ->
                                                    {
                                                        workbenchOpen = false
                                                        dismissKeyboard()
                                                        openUnified()
                                                    }
                                                },
                                                onToggleShowArchived = {
                                                    workbenchOpen = false
                                                    workspaceHistory = null
                                                    teamsOnly = false
                                                    onToggleShowArchived(!showArchived)
                                                }
                                            )
                                        }

                                        if (!teamsOnly) {
                                            item("v6-mode-bar") {
                                                ChatHistoryV5ModeBar(
                                                    showProjects = showProjectsTab,
                                                    showArchived = showArchived,
                                                    card = card,
                                                    colors = colors,
                                                    onSelectProjects = { isProj ->
                                                        showProjectsTab = isProj
                                                    },
                                                    onToggleArchived = {
                                                        workspaceHistory = null
                                                        teamsOnly = false
                                                        onToggleShowArchived(!showArchived)
                                                    },
                                                )
                                            }
                                        }

                                        if (teamsOnly) {
                                            chatHistoryTeamsSection(
                                                paseoConnected = paseoConnected,
                                                paseoDirectoryReady = paseoDirectoryReady,
                                                paseoError = paseoError,
                                                teams = teams,
                                                selectedTeam = selectedTeam,
                                                searchQuery = searchQuery,
                                                colors = colors,
                                                onOpenPaseoSettings = {
                                                    dismissKeyboard()
                                                    onOpenPaseoSettings()
                                                },
                                                onNewTeamChat = {
                                                    dismissKeyboard()
                                                    onNewTeamChat()
                                                },
                                                onSelectConversation = { id ->
                                                    dismissKeyboard()
                                                    onSelectConversation(id)
                                                },
                                                onSelectTeam = { selectedTeamId = it }
                                            )
                                        } else if (viewState != "content") {
                                            item("history-state") {
                                                Box(dsObjectItemMotion().fillMaxWidth()) {
                                                    ChatHistoryDrawerStatusView(
                                                        state = viewState,
                                                        searchQuery = searchQuery,
                                                        showArchived = showArchived,
                                                        errorMessage = errorMessage,
                                                        onRetry = onRetry
                                                    )
                                                }
                                            }
                                        } else {
                                            // Tier 1: Ultra-light running strip + horizontal pinned pills (0dp when empty).
                                            if (!showArchived && !searching && (runTargets.isNotEmpty() || page.pinnedRootChats.isNotEmpty())) {
                                                item("v5-status-tier") {
                                                    ChatHistoryV5StatusTier(
                                                        runTargets = runTargets,
                                                        pinnedChats = page.pinnedRootChats,
                                                        acpProviders = acpProviders,
                                                        isOpen = drawerVisible,
                                                        colors = colors,
                                                        onSelectConversation = { id ->
                                                            dismissKeyboard()
                                                            onSelectConversation(id)
                                                        },
                                                        onUnpinConversation = { id ->
                                                            ai.antigem.data.preferences.PinnedChats.setPinned(id, false)
                                                        }
                                                    )
                                                }
                                            }

                                            if (!showProjectsTab) {
                                                val visibleTree = buildVisibleChatTree(
                                                    page.topLevelChats, page.subagentsByParent, visibleExpandedParents
                                                )
                                                item("v6-recent-chats-card") {
                                                    DsGroupedCard(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(bottom = 16.dp),
                                                    ) {
                                                        visibleTree.forEachIndexed { index, item ->
                                                            if (index > 0) {
                                                                DsInsetDivider(startIndent = 44.dp)
                                                            }
                                                            Box(
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                                            ) {
                                                                historyRow(item, activeAgent == null)
                                                            }
                                                        }
                                                    }
                                                }
                                            } else {
                                                val (systemWorkspaces, formalWorkspaces) = page.workspaceEntries.partition { (key, _) ->
                                                    isSystemOrTempWorkspaceKey(key)
                                                }
                                                if (formalWorkspaces.isNotEmpty()) {
                                                    item("v5-workspaces-card") {
                                                        val wsTitle = if (activeAgent == null) {
                                                            stringResource(R.string.chat_history_drawer_workspaces)
                                                        } else {
                                                            "${activeAgent.label} · ${stringResource(R.string.chat_history_drawer_workspaces)}"
                                                        }
                                                        ChatHistoryV5WorkspaceCard(
                                                            workspaces = formalWorkspaces,
                                                            acpProviders = acpProviders,
                                                            groupLabels = page.groupLabels,
                                                            runningConversationIds = runningIds,
                                                            showAgentContext = activeAgent == null,
                                                            sectionTitle = wsTitle,
                                                            colors = colors,
                                                            onOpenWorkspace = { groupKey, label ->
                                                                workbenchOpen = false
                                                                workspaceHistory = groupKey to label
                                                            },
                                                            onShowWorkspaceDetails = { workspaceDetails = it },
                                                            mutedFolders = false,
                                                            expandedWorkspaceKeys = expandedWorkspaceKeys,
                                                            onToggleWorkspaceExpand = { key ->
                                                                expandedWorkspaceKeys = if (key in expandedWorkspaceKeys) {
                                                                    expandedWorkspaceKeys - key
                                                                } else {
                                                                    expandedWorkspaceKeys + key
                                                                }
                                                            },
                                                            subagentsByParent = page.subagentsByParent,
                                                            visibleExpandedParents = visibleExpandedParents,
                                                            historyRow = historyRow,
                                                        )
                                                    }
                                                }
                                                if (systemWorkspaces.isNotEmpty()) {
                                                    item("v6-system-workspaces-card") {
                                                        ChatHistoryV5WorkspaceCard(
                                                            workspaces = systemWorkspaces,
                                                            acpProviders = acpProviders,
                                                            groupLabels = page.groupLabels,
                                                            runningConversationIds = runningIds,
                                                            showAgentContext = activeAgent == null,
                                                            sectionTitle = stringResource(R.string.chat_history_drawer_other_dirs),
                                                            colors = colors,
                                                            onOpenWorkspace = { groupKey, label ->
                                                                workbenchOpen = false
                                                                workspaceHistory = groupKey to label
                                                            },
                                                            onShowWorkspaceDetails = { workspaceDetails = it },
                                                            mutedFolders = true,
                                                            sectionCollapsible = true,
                                                            sectionExpanded = otherDirsExpanded,
                                                            onToggleSectionExpanded = { otherDirsExpanded = !otherDirsExpanded },
                                                            expandedWorkspaceKeys = expandedWorkspaceKeys,
                                                            onToggleWorkspaceExpand = { key ->
                                                                expandedWorkspaceKeys = if (key in expandedWorkspaceKeys) {
                                                                    expandedWorkspaceKeys - key
                                                                } else {
                                                                    expandedWorkspaceKeys + key
                                                                }
                                                            },
                                                            subagentsByParent = page.subagentsByParent,
                                                            visibleExpandedParents = visibleExpandedParents,
                                                            historyRow = historyRow,
                                                        )
                                                    }
                                                }

                                                // Tier 3: Unassigned Quick Chats sitting directly on canvas (NO white card).
                                                if (page.quickChats.isNotEmpty()) {
                                                    val limit = quickChatCollapsedLimit()
                                                    val showAllQuick = quickChatsExpanded || searching || page.quickChats.size <= limit
                                                    val displayedQuick = if (showAllQuick) page.quickChats else page.quickChats.take(limit)
                                                    val quickTree = buildVisibleChatTree(
                                                        displayedQuick, page.subagentsByParent, visibleExpandedParents
                                                    )
                                                    item("v5-quick-header") {
                                                        ChatHistoryV5QuickChatsHeader(
                                                            count = page.quickChats.size,
                                                            colors = colors,
                                                        )
                                                    }
                                                    itemsIndexed(quickTree, key = { _, item -> "leaf_${item.conv.id}" }) { index, item ->
                                                        Column(dsObjectItemMotion().fillMaxWidth()) {
                                                            if (index > 0) {
                                                                DsInsetDivider(startIndent = 36.dp)
                                                            }
                                                            historyRow(item, activeAgent == null)
                                                        }
                                                    }
                                                    if (!searching && page.quickChats.size > limit) {
                                                        item("v5-quick-toggle") {
                                                            ChatHistoryV5QuickChatsToggle(
                                                                expanded = quickChatsExpanded,
                                                                hiddenCount = page.quickChats.size - limit,
                                                                colors = colors,
                                                                onToggle = { quickChatsExpanded = !quickChatsExpanded },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Level-2 Workspace Detail Page (M11 RECEDE_CARD + predictive back).
                            val activeDetail = renderedWorkspaceHistory
                            if (activeDetail != null && showProjectsTab && !teamsOnly) {
                                ChatHistoryV5WorkspaceDetailPage(
                                    activeDetail = activeDetail,
                                    detailChats = currentPage.grouped[activeDetail.first].orEmpty(),
                                    subagentsByParent = currentPage.subagentsByParent,
                                    visibleExpandedParents = if (searching) {
                                        expandedParentIds + currentPage.subagentsByParent.keys
                                    } else expandedParentIds,
                                    detailEnterGeneration = detailEnterGeneration,
                                    detailProgress = detailProgress,
                                    detailBack = detailBack,
                                    reducedMotion = reducedMotion,
                                    canvas = canvas,
                                    card = card,
                                    colors = colors,
                                    statusBarTop = statusBarTop,
                                    bottomEdgeHeight = bottomEdgeHeight,
                                    showArchived = showArchived,
                                    showAgentLogo = agentFilter == null,
                                    acpProviders = acpProviders,
                                    historyRow = historyRow,
                                    onBack = { workspaceHistory = null },
                                    onFinishDetail = ::finishDetail,
                                    onToggleShowArchived = {
                                        workspaceHistory = null
                                        teamsOnly = false
                                        onToggleShowArchived(!showArchived)
                                    },
                                    onTerminal = { dismissKeyboard(); onTerminal() },
                                    onFiles = onFiles?.let { openFiles ->
                                        { dismissKeyboard(); openFiles() }
                                    },
                                    onNewChat = { dismissKeyboard(); onNewChat() }
                                )
                            }
                        }
                    }

                    // Top edge progressive blur & 1:1 symmetrical V5 top bar.
                    Box(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(topEdgeHeight.coerceAtLeast(0.dp))
                            .dsEdgeMaterial(
                                base = canvas,
                                edge = DsEdge.Top,
                                backdrop = drawerVisible,
                                solidFraction = if (topBarVisible) 0.34f else 0f
                            )
                    )
                    val topTitle = when {
                        teamsOnly -> selectedTeam?.root?.title ?: stringResource(R.string.chat_history_drawer_team)
                        showArchived -> stringResource(R.string.chat_history_drawer_archived_title)
                        else -> agentFilter?.label ?: stringResource(R.string.chat_history_drawer_all_models)
                    }
                    DsOverlayVisibility(
                        visible = topBarVisible,
                        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleIn(
                                initialScale = 0.90f,
                                transformOrigin = TransformOrigin(0.5f, 0f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideInVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { -it / 2 },
                        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleOut(
                                targetScale = 0.90f,
                                transformOrigin = TransformOrigin(0.5f, 0f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideOutVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { -it / 2 },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = statusBarTop + 8.dp, start = 16.dp, end = 16.dp)
                    ) {
                        ChatHistoryV5TopBar(
                            isOpen = drawerVisible,
                            title = topTitle,
                            workbenchOpen = workbenchOpen,
                            showWorkbenchHint = false,
                            showBackLeading = teamsOnly || showArchived,
                            searchActive = searchActive,
                            searchQuery = searchQuery,
                            searchFocusRequester = searchFocusRequester,
                            card = card,
                            colors = colors,
                            onLeadingClick = {
                                dismissKeyboard()
                                when {
                                    teamsOnly -> if (selectedTeamId != null) selectedTeamId = null else teamsOnly = false
                                    showArchived -> onToggleShowArchived(false)
                                    else -> onOpenSettings()
                                }
                            },
                            onToggleWorkbench = {
                                dismissKeyboard()
                                workbenchOpen = !workbenchOpen
                            },
                            onSearchQueryChange = {
                                searchQuery = it
                                onSearchQueryChange(it)
                            },
                            onSearchFocusChange = { searchFocused = it },
                            onSubmitSearch = {
                                dismissKeyboard()
                                searchActive = false
                                if (!teamsOnly) advancedQuery = searchQuery
                            },
                            onClearSearch = {
                                dismissKeyboard()
                                searchQuery = ""
                                onSearchQueryChange("")
                                searchActive = false
                            },
                            onOpenSearch = {
                                if (drawerVisible) {
                                    workbenchOpen = false
                                    searchActive = true
                                }
                            },
                            onRequestKeyboardShow = { keyboard?.show() }
                        )
                    }

                    // Bottom edge scrim + clean single-row floating dock (Engine Pill left : New Chat right).
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(bottomEdgeHeight)
                            .dsEdgeMaterial(base = canvas, edge = DsEdge.Bottom, backdrop = false)
                    )
                    if (!teamsOnly) {
                        ChatHistoryV5BottomEnginePill(
                            filterAgents = filterAgents,
                            selectedAgent = agentFilter,
                            conversationCounts = conversationCounts,
                            card = card,
                            isOpen = drawerVisible,
                            onSelectAgent = { agent ->
                                teamsOnly = false
                                selectAgent(agent)
                            },
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .then(bottomControlInsets)
                                .padding(start = 16.dp, bottom = 10.dp)
                                .dsDockCollapseLowerLayer(
                                    progress = { drawerDockCollapseProgress },
                                    slideDistanceDp = 64.dp
                                )
                        )
                    }

                    ChatHistoryV5NewChatButton(
                        card = card,
                        colors = colors,
                        dockProgress = { drawerDockCollapseProgress },
                        onNewChat = { dismissKeyboard(); onNewChat() },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .then(bottomControlInsets)
                            .padding(end = 16.dp, bottom = 10.dp),
                    )

                    advancedQuery?.let { query ->
                        SearchChatsDialog(
                            conversations = currentPage.scopedConversations,
                            currentConversationId = currentConversationId,
                            initialQuery = query,
                            onSelectConversation = { id ->
                                dismissKeyboard()
                                onSelectConversation(id)
                            },
                            onDismiss = { advancedQuery = null }
                        )
                    }
                }
            }
        }
    }
}
