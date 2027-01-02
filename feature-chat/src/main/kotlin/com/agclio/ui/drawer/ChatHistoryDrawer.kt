package com.agclio.ui.drawer

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.Conversation
import com.agclio.navigation.rememberAppPredictiveBackProgress
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.ui.designsystem.DsClearMaterialBackdrop
import com.agclio.ui.designsystem.DsMaterialHost
import com.agclio.ui.designsystem.DsRouteMotionToken
import com.agclio.ui.designsystem.animatedProgress
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsMaterialSource
import com.agclio.ui.designsystem.dsObjectItemMotion
import com.agclio.ui.designsystem.rememberDsScrollDockCollapseState
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ChatHistoryDrawer(
    drawerState: DrawerState,
    conversations: List<Conversation>,
    currentConversationId: String?,
    runStates: com.agclio.data.session.SessionRunDirectory = com.agclio.data.session.SessionRunDirectory(),
    isLoading: Boolean = false,
    systemConnectionState: com.agclio.data.remote.SystemConnectionState = com.agclio.data.remote.SystemConnectionState.Offline,
    errorMessage: String? = null,
    isStreaming: Boolean = false,
    groupByWorkspace: Boolean = false,
    /** Archive view: only archived chats are listed (otherwise only the others). */
    showArchived: Boolean = false,
    onToggleShowArchived: (Boolean) -> Unit = {},
    onRetry: () -> Unit = {},
    onSelectConversation: (Conversation) -> Unit,
    onNewChat: () -> Unit,
    onDeleteConversation: (String) -> Unit,
    onForkConversation: (String) -> Unit = {},
    onHandoffConversation: (Conversation) -> Unit = {},
    onOpenUnifiedHistory: (() -> Unit)? = null,
    canForkAcp: (String) -> Boolean = { false },
    providerCapabilities: Map<com.agclio.data.session.ProviderId, com.agclio.data.session.ProviderCapabilities> = emptyMap(),
    currentProviderCapabilities: ((Conversation) -> com.agclio.data.session.ProviderCapabilities?)? = null,
    onSearchQueryChange: (String) -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenAgentTeamSettings: (() -> Unit)? = null,
    onOpenTeamDot: (() -> Unit)? = null,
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
    onVideo: (() -> Unit)? = null,
    connectedAcpIds: Set<String> = emptySet(),
    unavailableNativeAgents: Set<AgentKind> = emptySet(),
    openCodeChildWaits: Map<String, AgentRunPhase> = emptyMap(),
    showExitConfirmDialog: Boolean = false,
    onDismissExit: () -> Unit = {},
    onInlineApprove: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    onInlineDeny: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    prepareStopConversation: ((Conversation) -> (() -> Unit)?)? = null,
    onTogglePinConversation: ((String, Boolean) -> Unit)? = null,
    currentRunConversation: Conversation? = null,
    onSelectHistoryMessage: ((Conversation, String, String) -> Unit)? = null,
) {
    val owner = remember(runStates.profile, runStates.hosts) { runStates.historyDrawerOwner() }
    var drawerSheetWidthPx by remember { mutableIntStateOf(0) }
    val drawerVisible by rememberHistoryDrawerVisible(drawerState, isOpen, drawerSheetWidthPx)
    val searchQueryState = remember { mutableStateOf("") }
    var searchQuery by searchQueryState
    val advancedQueryState = remember { mutableStateOf<String?>(null) }
    var advancedQuery by advancedQueryState
    val searchActiveState = remember { mutableStateOf(false) }
    var searchActive by searchActiveState
    val searchFocusedState = remember { mutableStateOf(false) }
    val workbenchOpenState = remember { mutableStateOf(false) }
    var workbenchOpen by workbenchOpenState
    var quickChatsExpanded by remember(owner) { mutableStateOf(false) }
    var showProjectsTab by remember(groupByWorkspace) { mutableStateOf(groupByWorkspace) }
    var expandedWorkspaceKeys by remember(owner) { mutableStateOf(setOf<String>()) }
    var otherDirsExpanded by remember(owner) { mutableStateOf(false) }
    var retainChildOrigin by remember { mutableStateOf(false) }
    var childOriginWasHidden by remember { mutableStateOf(false) }
    val restoringChildOrigin = retainChildOrigin
    val drawerContextVisible = drawerVisible || restoringChildOrigin
    val searchFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val dismissKeyboard: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    LaunchedEffect(drawerVisible) {
        if (!drawerVisible && retainChildOrigin) {
            childOriginWasHidden = true
        } else if (drawerVisible && childOriginWasHidden) {
            retainChildOrigin = false
            childOriginWasHidden = false
        } else if (!drawerVisible) {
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
    var conversationToDelete by remember { mutableStateOf<Conversation?>(null) }
    var isInitialGracePeriod by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(3500)
        isInitialGracePeriod = false
    }
    val context = LocalContext.current
    val drawerCoroutineScope = rememberCoroutineScope()
    val latestOnSelectConversation by rememberUpdatedState(onSelectConversation)
    val latestOnSelectHistoryMessage by rememberUpdatedState(onSelectHistoryMessage)
    var pendingSelectJob by remember { mutableStateOf<Job?>(null) }
    val latestHistoryOwner by rememberUpdatedState(owner)
    val selectConversationCloseFirst: (Conversation) -> Unit = { row ->
        dismissKeyboard()
        pendingSelectJob?.cancel()
        pendingSelectJob = drawerCoroutineScope.launch {
            drawerState.close()
            if (latestHistoryOwner == owner) latestOnSelectConversation(row)
        }
    }

    val acpProviders by remember(context) { AcpPreferences.get(context).providers }.collectAsStateWithLifecycle()
    val preparedCatalog = rememberHistoryDrawerCatalog(owner, conversations, enabledAgents, acpProviders, showArchived)
    val catalog = key(owner, showArchived) { rememberHistoryFirstProjection(preparedCatalog) { it.visible.isNotEmpty() } }
    var chosenAgent by remember(owner) { mutableStateOf<HistoryDrawerAgentFilter?>(null) }
    val agentFilterKey = chosenAgent?.key
    val filterAgents = catalog?.filters ?: (listOf(null) + listOfNotNull(chosenAgent))
    val agentFilter = filterAgents.firstOrNull { it?.key == agentFilterKey } ?: chosenAgent
    fun selectAgent(filter: HistoryDrawerAgentFilter?) { chosenAgent = filter }
    LaunchedEffect(agentFilterKey, showArchived) { quickChatsExpanded = false }
    LaunchedEffect(agentFilterKey, preparedCatalog) {
        if (preparedCatalog != null && preparedCatalog.filters.none { it?.key == agentFilterKey }) chosenAgent = null
    }
    val pinnedIds = catalog?.pinnedIds.orEmpty()
    val conversationCounts = catalog?.counts.orEmpty()
    val route = HistoryDrawerRoute(owner, agentFilterKey, searchQuery, showProjectsTab, showArchived)
    val preparedPage = rememberHistoryDrawerPage(
        route, preparedCatalog, agentFilter, drawerContextVisible, currentConversationId,
        currentRunConversation, runStates, connectedAcpIds, unavailableNativeAgents,
        systemConnectionState.isHubOnline, openCodeChildWaits,
    )
    val committedPage = key(route) { rememberHistoryFirstProjection(preparedPage) { it.page.filtered.isNotEmpty() } }
    var lastPage by remember(owner) { mutableStateOf<HistoryDrawerRenderPage?>(null) }
    var previousPage by remember(owner) { mutableStateOf<HistoryDrawerRenderPage?>(null) }
    SideEffect {
        if (committedPage != null && committedPage !== lastPage) {
            if (lastPage?.route != committedPage.route) previousPage = lastPage
            lastPage = committedPage
        }
    }
    fun pageFor(route: HistoryDrawerRoute): HistoryDrawerRenderPage? =
        matchingHistoryDrawerPage(route, committedPage, lastPage, previousPage)
    val currentPage = pageFor(route)?.page ?: EmptyHistoryDrawerPage
    var workspaceHistory by remember(owner, drawerContextVisible, groupByWorkspace, showArchived) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var renderedWorkspaceHistory by remember(owner, drawerContextVisible, groupByWorkspace, showArchived) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var detailEnterGeneration by remember(owner, drawerContextVisible, groupByWorkspace, showArchived) {
        mutableIntStateOf(0)
    }
    val detailProgress = remember(owner, drawerContextVisible, groupByWorkspace, showArchived) {
        HistoryDetailMotion()
    }

    val searching = searchQuery.isNotBlank()
    var subagentSheetParent by remember(owner, drawerVisible, agentFilterKey, showProjectsTab, showArchived, searchQuery, workspaceHistory?.first) {
        mutableStateOf<String?>(null)
    }

    val historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit = { item, showAgentLogo ->
        HistoryDrawerConversationRow(
            item, showAgentLogo, currentConversationId, currentPage.selectedAncestors, runStates,
            openCodeChildWaits, systemConnectionState.isHubOnline, pinnedIds, providerCapabilities,
            currentProviderCapabilities, canForkAcp, showArchived || searching || showProjectsTab,
            onOpenSubagents = { dismissKeyboard(); subagentSheetParent = it },
            onSelectConversation = selectConversationCloseFirst,
            onForkConversation = onForkConversation, onHandoffConversation = onHandoffConversation,
            onRequestDelete = { conversationToDelete = it }, onTogglePinConversation = onTogglePinConversation,
            claudeActions = claudeActions, onInlineApprove = onInlineApprove, onInlineDeny = onInlineDeny,
            prepareStopConversation = prepareStopConversation,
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

    subagentSheetParent?.let { parentId ->
        val parent = currentPage.filtered.firstOrNull { it.id == parentId }
        if (parent == null || currentPage.subagentsByParent[parentId].isNullOrEmpty()) {
            if (pageFor(route) != null) LaunchedEffect(parentId) { subagentSheetParent = null }
        } else {
            HistorySubagentSheet(parent, currentPage.subagentsByParent, runStates, systemConnectionState.isHubOnline, onDismiss = { subagentSheetParent = null }) { child ->
                retainChildOrigin = true
                subagentSheetParent = null
                selectConversationCloseFirst(child)
            }
        }
    }
    ChatHistoryDrawerDialogs(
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
    BackHandler(enabled = isOpen && !searchActive && !workbenchOpen && showArchived && workspaceHistory == null) {
        onToggleShowArchived(false)
    }
    fun finishDetail() {
        renderedWorkspaceHistory = null
        workspaceHistory = null
        detailProgress.reset()
    }
    val detailBack = rememberAppPredictiveBackProgress(
        enabled = isOpen && drawerState.isOpen && !searchActive && workspaceHistory != null,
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
                Box(if (drawerVisible) Modifier.fillMaxSize().imePadding() else Modifier.fillMaxSize()) {
                    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                    val reducedMotion = AgclioDesign.reducedMotion
                    val topBarHeight = AgclioDesign.sizes.topBarCircleButton + 26.dp
                    val topBarVisible = renderedWorkspaceHistory == null && workspaceHistory == null
                    val topEdgeHeight by animateDpAsState(
                        targetValue = if (topBarVisible) statusBarTop + topBarHeight else statusBarTop + 10.dp,
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
                        label = "drawer_v5_top_edge_height"
                    )
                    val bottomFadeHeight = 82.dp
                    val navigationBottom = WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)
                    val visibleNavigationHeight = (if (drawerVisible) navigationBottom.exclude(WindowInsets.imeAnimationTarget) else navigationBottom)
                        .asPaddingValues().calculateBottomPadding()
                    val bottomEdgeHeight = bottomFadeHeight + visibleNavigationHeight
                    val bottomControlInsets = Modifier.windowInsetsPadding(navigationBottom)

                    val isEngineConnecting = agyEnabled && (
                        systemConnectionState.status == com.agclio.data.remote.SystemStatus.STARTING ||
                            systemConnectionState.status == com.agclio.data.remote.SystemStatus.ACQUIRING_CSRF ||
                            (systemConnectionState.status == com.agclio.data.remote.SystemStatus.OFFLINE && isInitialGracePeriod)
                        ) && conversations.isEmpty()
                    val drawerDockLocked = searchActive || !drawerVisible || !topBarVisible
                    val drawerDockCollapse = rememberDsScrollDockCollapseState(lockedExpanded = drawerDockLocked)
                    val drawerDockCollapseProgressState = drawerDockCollapse.animatedProgress(lockedExpanded = drawerDockLocked)

                    val latestAgentFilter by rememberUpdatedState(agentFilter)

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
                                val activeModeTab = when {
                                    showArchived -> 2
                                    showProjectsTab -> 1
                                    else -> 0
                                }
                                AnimatedContent(
                                    targetState = Pair(agentFilter, activeModeTab),
                                    transitionSpec = {
                                        val (oldAgent, oldTab) = initialState
                                        val (newAgent, newTab) = targetState
                                        val direction = if (oldTab != newTab) {
                                            if (newTab >= oldTab) 1 else -1
                                        } else {
                                            val oldIdx = filterAgents.indexOf(oldAgent).coerceAtLeast(0)
                                            val newIdx = filterAgents.indexOf(newAgent).coerceAtLeast(0)
                                            if (newIdx >= oldIdx) 1 else -1
                                        }
                                        AppMotion.Transitions.tickerSlide(
                                            horizontal = true,
                                            direction = direction,
                                            reducedMotion = reducedMotion,
                                        ) using SizeTransform(clip = false)
                                    },
                                    label = "drawer_v5_engine_and_tab_page_swap",
                                ) { (activeAgent, pageModeTab) ->
                                    val pageShowProjects = pageModeTab == 1
                                    val pageShowArchived = pageModeTab == 2
                                    DsRouteMotionToken(active = transition.isRunning)
                                    val render = pageFor(route.copy(agentKey = activeAgent?.key, projects = pageShowProjects, archived = pageShowArchived))
                                    val page = render?.page ?: EmptyHistoryDrawerPage
                                    val showSkeleton = render == null ||
                                        (isLoading && conversations.isEmpty() && errorMessage.isNullOrBlank())

                                    val viewState = when {
                                        isEngineConnecting -> "engine_warming"
                                        showSkeleton -> "loading"
                                        !errorMessage.isNullOrBlank() && page.filtered.isEmpty() -> "error"
                                        page.filtered.isEmpty() -> "empty"
                                        else -> "content"
                                    }
                                    val runTargets = render?.runTargets.orEmpty()
                                    val globalRunTargets = render?.globalRunTargets
                                        ?: lastPage?.globalRunTargets.orEmpty()
                                    val runningIds = render?.runningIds.orEmpty()

                                    val pageListState = remember(owner, activeAgent, pageModeTab) { LazyListState() }
                                    LaunchedEffect(drawerVisible, searchQuery, groupByWorkspace, pageListState) {
                                        if (drawerVisible && !restoringChildOrigin && pageListState.firstVisibleItemIndex > 0) {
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
                                    val agentRenderSections = render?.agentSections.orEmpty()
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
                                                onVideo = onVideo?.let { openVideo ->
                                                    {
                                                        workbenchOpen = false
                                                        dismissKeyboard()
                                                        openVideo()
                                                    }
                                                },
                                                onOpenUnifiedHistory = onOpenUnifiedHistory?.let { openUnified ->
                                                    {
                                                        workbenchOpen = false
                                                        dismissKeyboard()
                                                        openUnified()
                                                    }
                                                },
                                                onOpenAgentTeamSettings = onOpenAgentTeamSettings?.let { openAgentTeam ->
                                                    {
                                                        workbenchOpen = false
                                                        dismissKeyboard()
                                                        openAgentTeam()
                                                    }
                                                },
                                            )
                                        }

                                        if (globalRunTargets.isNotEmpty()) {
                                            item("global-run-workbench") {
                                                ChatHistoryV5StatusTier(
                                                    runTargets = globalRunTargets,
                                                    pinnedChats = emptyList(),
                                                    acpProviders = acpProviders,
                                                    isOpen = drawerVisible,
                                                    colors = colors,
                                                    onSelectConversation = selectConversationCloseFirst,
                                                    onUnpinConversation = {},
                                                    prepareStopConversation = prepareStopConversation,
                                                )
                                            }
                                        }
                                        item("v6-mode-bar") {
                                            ChatHistoryV5ModeBar(
                                                showProjects = showProjectsTab,
                                                showArchived = showArchived,
                                                onSelectProjects = { isProj ->
                                                    showProjectsTab = isProj
                                                },
                                                onToggleArchived = {
                                                    workspaceHistory = null
                                                    onToggleShowArchived(!showArchived)
                                                },
                                            )
                                        }
                                        if (!pageShowArchived && !searching && onOpenTeamDot != null) {
                                            item("v6-dot-entry") {
                                                ChatHistoryV5DotEntryCard(
                                                    colors = colors,
                                                    onClick = {
                                                        workbenchOpen = false
                                                        dismissKeyboard()
                                                        onOpenTeamDot()
                                                    },
                                                )
                                            }
                                        }

                                        if (viewState != "content") {
                                            item("history-state") {
                                                Box(dsObjectItemMotion().fillMaxWidth()) {
                                                    ChatHistoryDrawerStatusView(
                                                        state = viewState,
                                                        searchQuery = searchQuery,
                                                        showArchived = pageShowArchived,
                                                        errorMessage = errorMessage,
                                                        onRetry = onRetry
                                                    )
                                                }
                                            }
                                        } else {
                                            if (!pageShowProjects) {
                                                if (!pageShowArchived && !searching) {
                                                    agentViewSectionsContent(
                                                        renderSections = agentRenderSections,
                                                        showAgentLogo = activeAgent == null,
                                                        colors = colors,
                                                        historyRow = historyRow,
                                                    )
                                                } else {
                                                    flatChatsCardContent(
                                                        visibleTree = page.flatVisibleTree,
                                                        showAgentLogo = activeAgent == null,
                                                        historyRow = historyRow,
                                                    )
                                                }
                                            } else {
                                                // Tier 1: Ultra-light running strip + horizontal pinned pills in Projects tab.
                                                if (!pageShowArchived && !searching && (runTargets.isNotEmpty() || page.pinnedRootChats.isNotEmpty())) {
                                                    item("v5-status-tier") {
                                                        ChatHistoryV5StatusTier(
                                                            runTargets = runTargets,
                                                            showRunning = false,
                                                            pinnedChats = page.pinnedRootChats,
                                                            acpProviders = acpProviders,
                                                            isOpen = drawerVisible,
                                                            colors = colors,
                                                            onSelectConversation = { id ->
                                                                selectConversationCloseFirst(id)
                                                            },
                                                            onUnpinConversation = { id ->
                                                                onTogglePinConversation?.invoke(id, false)
                                                            }
                                                        )
                                                    }
                                                }
                                                projectsTabContent(
                                                    page = page,
                                                    activeAgent = activeAgent,
                                                    acpProviders = acpProviders,
                                                    runningIds = runningIds,
                                                    colors = colors,
                                                    searching = searching,
                                                    expandedWorkspaceKeys = expandedWorkspaceKeys,
                                                    otherDirsExpanded = otherDirsExpanded,
                                                    quickChatsExpanded = quickChatsExpanded,
                                                    onOpenWorkspace = { groupKey, label ->
                                                        workbenchOpen = false
                                                        workspaceHistory = groupKey to label
                                                    },
                                                    onOpenProjectInstructions = onOpenProjectInstructions,
                                                    onToggleWorkspaceExpand = { key ->
                                                        expandedWorkspaceKeys = if (key in expandedWorkspaceKeys) {
                                                            expandedWorkspaceKeys - key
                                                        } else {
                                                            expandedWorkspaceKeys + key
                                                        }
                                                    },
                                                    onToggleOtherDirsExpanded = { otherDirsExpanded = !otherDirsExpanded },
                                                    onToggleQuickChatsExpanded = { quickChatsExpanded = !quickChatsExpanded },
                                                    historyRow = historyRow,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Level-2 Workspace Detail Page (M11 RECEDE_CARD + predictive back).
                            val activeDetail = renderedWorkspaceHistory
                            if (activeDetail != null && showProjectsTab) {
                                ChatHistoryV5WorkspaceDetailPage(
                                    activeDetail = activeDetail,
                                    detailChats = currentPage.grouped[activeDetail.first].orEmpty(),
                                    subagentsByParent = currentPage.subagentsByParent,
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

                    HistoryDrawerChrome(
                        drawerVisible, topBarVisible, topEdgeHeight, bottomEdgeHeight, statusBarTop,
                        bottomControlInsets, { drawerDockCollapseProgressState.value }, reducedMotion,
                        canvas, card, colors, showArchived, searchFocusRequester,
                        filterAgents, agentFilter, conversationCounts, workbenchOpenState, searchActiveState, searchQueryState, searchFocusedState,
                        advancedQueryState, dismissKeyboard, onToggleShowArchived, onOpenSettings,
                        onSearchQueryChange, { keyboard?.show() }, ::selectAgent, onNewChat,
                    )

                    advancedQuery?.let { query ->
                        SearchChatsDialog(
                            historyOwner = owner,
                            conversations = currentPage.scopedConversations,
                            currentConversationId = currentConversationId,
                            initialQuery = query,
                            onSelectConversation = { row, messageId, searchScope ->
                                if (messageId == null || latestOnSelectHistoryMessage == null) {
                                    selectConversationCloseFirst(row)
                                } else {
                                    dismissKeyboard()
                                    pendingSelectJob?.cancel()
                                    pendingSelectJob = drawerCoroutineScope.launch {
                                        drawerState.close()
                                        if (latestHistoryOwner == owner && searchScope == com.agclio.data.history.UnifiedConversationStore.storageScope())
                                            latestOnSelectHistoryMessage?.invoke(row, messageId, searchScope)
                                    }
                                }
                            },
                            onDismiss = { advancedQuery = null }
                        )
                    }
                }
            }
        }
    }
}
