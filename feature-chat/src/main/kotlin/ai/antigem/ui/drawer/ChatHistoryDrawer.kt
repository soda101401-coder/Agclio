package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.Conversation
import ai.antigem.navigation.rememberAppPredictiveBackProgress
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsClearMaterialBackdrop
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.animatedProgress
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.rememberDsScrollDockCollapseState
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatHistoryDrawer(
    drawerState: DrawerState,
    conversations: List<Conversation>,
    currentConversationId: String?,
    runStates: ai.antigem.data.session.SessionRunDirectory = ai.antigem.data.session.SessionRunDirectory(),
    isLoading: Boolean = false,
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
    providerCapabilities: Map<ai.antigem.data.session.ProviderId, ai.antigem.data.session.ProviderCapabilities> = emptyMap(),
    currentProviderCapabilities: ((Conversation) -> ai.antigem.data.session.ProviderCapabilities?)? = null,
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
    onDismissExit: () -> Unit = {},
    onInlineApprove: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    onInlineDeny: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    prepareStopConversation: ((Conversation) -> (() -> Unit)?)? = null,
    onTogglePinConversation: ((String, Boolean) -> Unit)? = null,
    currentRunConversation: Conversation? = null,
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
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) {
            ai.antigem.data.preferences.PinnedChats.init(context)
        }
    }
    val localPinnedIds by ai.antigem.data.preferences.PinnedChats.ids.collectAsStateWithLifecycle()
    val pinnedIds = remember(localPinnedIds, conversations) { combinePinnedIds(localPinnedIds, conversations) }
    val drawerCoroutineScope = rememberCoroutineScope()
    val latestOnSelectConversation by rememberUpdatedState(onSelectConversation)
    var pendingSelectJob by remember { mutableStateOf<Job?>(null) }
    val selectConversationCloseFirst: (String) -> Unit = { id ->
        dismissKeyboard()
        pendingSelectJob?.cancel()
        pendingSelectJob = drawerCoroutineScope.launch {
            drawerState.close()
            latestOnSelectConversation(id)
        }
    }

    var teamsOnly by remember { mutableStateOf(false) }
    var selectedTeamId by remember { mutableStateOf<String?>(null) }
    val teams = remember(paseoAgents) { buildPaseoTeams(paseoAgents) }
    val selectedTeam = teams.firstOrNull { it.root.id == selectedTeamId }
    LaunchedEffect(teamsOnly) { if (!teamsOnly) selectedTeamId = null }
    LaunchedEffect(paseoEnabled) { if (!paseoEnabled) { teamsOnly = false; selectedTeamId = null } }

    val acpProviders by remember(context) { AcpPreferences.get(context).providers }.collectAsStateWithLifecycle()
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

    val archivedIds = remember(conversations) { archivedConversationIds(conversations) }
    // Counting, filtering and the All route use one archive projection.
    val visibleConversations = remember(conversations, archivedIds, showArchived) {
        conversations.filter { !it.hideFromConversationList && (it.id in archivedIds) == showArchived }
    }
    val conversationCounts = remember(visibleConversations, filterAgents) {
        filterAgents.associateWith { filter ->
            if (filter == null) visibleConversations.size else visibleConversations.count(filter::matches)
        }
    }
    val currentPage = rememberHistoryDrawerPage(
        visibleConversations, agentFilter, searchQuery, pinnedIds, showProjectsTab,
        drawerContextVisible, showArchived, teamsOnly, currentConversationId
    )
    var cachedPreviousPageKey by remember { mutableStateOf<String?>(null) }
    var cachedPreviousPage by remember { mutableStateOf<HistoryDrawerPage?>(null) }
    var lastObservedPageKey by remember { mutableStateOf<String?>(agentFilter?.key) }
    var lastObservedPage by remember { mutableStateOf(currentPage) }
    if (agentFilter?.key != lastObservedPageKey) {
        cachedPreviousPageKey = lastObservedPageKey
        cachedPreviousPage = lastObservedPage
        lastObservedPageKey = agentFilter?.key
    }
    lastObservedPage = currentPage
    var workspaceHistory by remember(drawerContextVisible, groupByWorkspace, showArchived, teamsOnly) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var renderedWorkspaceHistory by remember(drawerContextVisible, groupByWorkspace, showArchived, teamsOnly) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var detailEnterGeneration by remember(drawerContextVisible, groupByWorkspace, showArchived, teamsOnly) {
        mutableIntStateOf(0)
    }
    val detailProgress = remember(drawerContextVisible, groupByWorkspace, showArchived, teamsOnly) {
        HistoryDetailMotion()
    }

    val searching = searchQuery.isNotBlank()
    var subagentSheetParent by remember(drawerVisible, agentFilterKey, showProjectsTab, showArchived, searchQuery, workspaceHistory?.first) {
        mutableStateOf<String?>(null)
    }

    val historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit = { item, showAgentLogo ->
        val conv = item.conv
        val isSelected = conv.id == currentConversationId || conv.id in currentPage.selectedAncestors
        val rawPhase = runStates[conv]
            ?.phase
        val phase = rawPhase?.takeUnless { it == AgentRunPhase.IDLE }
        val childWait = if (!conv.paseo && conv.acpProvider == null &&
            conv.agent == AgentKind.OPENCODE && conv.parentConversationId != null
        ) openCodeChildWaits[conv.id] else null
        val isNeedsYou = conv.isNeedsYou(rawPhase, childWait)
        val isActivelyRunning = conv.isWorkingEffective(phase, systemConnectionState.isHubOnline)
        val isScheduledOrBackground = phase == null && systemConnectionState.isHubOnline &&
            !isActivelyRunning && (conv.notFullyIdle || conv.hasActivity)
        val effectivePinned = conv.isPinnedEffective(pinnedIds)
        val menuCaps = resolveConversationMenuCapabilities(
            conv = conv,
            capabilities = if (currentProviderCapabilities != null) {
                currentProviderCapabilities(conv)
            } else providerCapabilities[conv.toProviderId()],
            canForkAcp = canForkAcp,
        )

        ChatHistoryItemRow(
            conv = conv,
            showAgentLogo = showAgentLogo,
            isSelected = isSelected,
            isActivelyRunning = isActivelyRunning,
            isScheduledOrBackground = isScheduledOrBackground,
            showHistoryTime = showArchived || searching || showProjectsTab,
            subagentCount = item.subagents.size,
            isSubagent = item.depth > 0,
            onOpenSubagents = { dismissKeyboard(); subagentSheetParent = conv.id },
            onSelectConversation = {
                selectConversationCloseFirst(conv.id)
            },
            onForkConversation = onForkConversation,
            onHandoffConversation = onHandoffConversation,
            canFork = menuCaps.canFork,
            canRename = menuCaps.canRename,
            canArchive = menuCaps.canArchive,
            canDelete = menuCaps.canDelete,
            onRequestDelete = { conversationToDelete = it },
            isPinned = item.depth == 0 && effectivePinned,
            onTogglePin = if (item.depth == 0) {
                {
                    val nextPinned = !effectivePinned
                    ai.antigem.data.preferences.PinnedChats.setPinned(conv.id, nextPinned)
                    onTogglePinConversation?.invoke(conv.id, nextPinned)
                }
            } else null,
            claudeActions = claudeActions,
            isNeedsYou = isNeedsYou,
            onInlineApprove = onInlineApprove,
            onInlineDeny = onInlineDeny,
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
            LaunchedEffect(parentId) { subagentSheetParent = null }
        } else {
            HistorySubagentSheet(parent, currentPage.subagentsByParent, runStates, systemConnectionState.isHubOnline, onDismiss = { subagentSheetParent = null }) { child ->
                retainChildOrigin = true
                subagentSheetParent = null
                selectConversationCloseFirst(child.id)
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
                                    val page = when (activeAgent?.key) {
                                        agentFilter?.key -> currentPage
                                        cachedPreviousPageKey -> cachedPreviousPage ?: currentPage
                                        else -> currentPage
                                    }
                                    val showSkeleton =
                                        isLoading && conversations.isEmpty() && errorMessage.isNullOrBlank()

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
                                    val globalRunTargets = remember(
                                        currentRunConversation, conversations, runStates, connectedAcpIds,
                                        unavailableNativeAgents, systemConnectionState.isHubOnline,
                                        paseoEnabled, paseoConnected, openCodeChildWaits,
                                    ) {
                                        historyDrawerRunTargets(
                                            listOfNotNull(currentRunConversation) + conversations, null, runStates, connectedAcpIds,
                                            if (systemConnectionState.isHubOnline) unavailableNativeAgents else unavailableNativeAgents + AgentKind.AGY,
                                            paseoEnabled && paseoConnected, openCodeChildWaits,
                                        )
                                    }
                                    val runningIds = remember(runTargets) {
                                        runTargets.map { it.conversation.id }.toSet()
                                    }

                                    val pageListState = remember(activeAgent, showArchived, teamsOnly) { LazyListState() }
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
                                    val showAgentSections = !showProjectsTab && !showArchived && !searching
                                    val initialAgentRenderSections = remember {
                                        if (showAgentSections) {
                                            val raw = buildAgentViewSections(
                                                conversations = page.topLevelChats,
                                                localPinnedIds = pinnedIds,
                                                runStates = runStates,
                                                currentConversationId = currentConversationId,
                                                isHubOnline = systemConnectionState.isHubOnline,
                                                openCodeChildWaits = openCodeChildWaits,
                                            )
                                            buildAgentViewRenderSections(raw, page.subagentsByParent)
                                        } else {
                                            emptyList()
                                        }
                                    }
                                    val agentRenderSections by produceState(
                                        initialValue = initialAgentRenderSections,
                                        page.topLevelChats,
                                        page.subagentsByParent,
                                        pinnedIds,
                                        runStates,
                                        currentConversationId,
                                        systemConnectionState.isHubOnline,
                                        openCodeChildWaits,
                                        showAgentSections,
                                    ) {
                                        value = if (showAgentSections) {
                                            withContext(Dispatchers.Default) {
                                                val raw = buildAgentViewSections(
                                                    conversations = page.topLevelChats,
                                                    localPinnedIds = pinnedIds,
                                                    runStates = runStates,
                                                    currentConversationId = currentConversationId,
                                                    isHubOnline = systemConnectionState.isHubOnline,
                                                    openCodeChildWaits = openCodeChildWaits,
                                                )
                                                buildAgentViewRenderSections(raw, page.subagentsByParent)
                                            }
                                        } else {
                                            emptyList()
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
                                        if (!teamsOnly) {
                                            item("v6-mode-bar") {
                                                ChatHistoryV5ModeBar(
                                                    showProjects = showProjectsTab,
                                                    showArchived = showArchived,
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
                                            if (!showArchived && !searching && onOpenTeamDot != null) {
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
                                                    selectConversationCloseFirst(id)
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
                                            if (!showProjectsTab) {
                                                if (!showArchived && !searching) {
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
                                                if (!showArchived && !searching && (runTargets.isNotEmpty() || page.pinnedRootChats.isNotEmpty())) {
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
                                                                ai.antigem.data.preferences.PinnedChats.setPinned(id, false)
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
                            if (activeDetail != null && showProjectsTab && !teamsOnly) {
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

                    val topTitle = when {
                        teamsOnly -> selectedTeam?.root?.title ?: stringResource(R.string.chat_history_drawer_team)
                        showArchived -> stringResource(R.string.chat_history_drawer_archived_title)
                        else -> agentFilter?.label ?: stringResource(R.string.chat_history_drawer_home_title)
                    }
                    ChatHistoryDrawerChromeOverlays(
                        drawerVisible = drawerVisible,
                        topBarVisible = topBarVisible,
                        topEdgeHeight = topEdgeHeight,
                        bottomEdgeHeight = bottomEdgeHeight,
                        statusBarTop = statusBarTop,
                        bottomControlInsets = bottomControlInsets,
                        drawerDockCollapseProgress = { drawerDockCollapseProgressState.value },
                        reducedMotion = reducedMotion,
                        canvas = canvas,
                        card = card,
                        colors = colors,
                        topTitle = topTitle,
                        workbenchOpen = workbenchOpen,
                        teamsOnly = teamsOnly,
                        showArchived = showArchived,
                        searchActive = searchActive,
                        searchQuery = searchQuery,
                        searchFocusRequester = searchFocusRequester,
                        filterAgents = filterAgents,
                        agentFilter = agentFilter,
                        conversationCounts = conversationCounts,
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
                        onRequestKeyboardShow = { keyboard?.show() },
                        onSelectAgent = { agent ->
                            teamsOnly = false
                            selectAgent(agent)
                        },
                        onNewChat = { dismissKeyboard(); onNewChat() },
                    )

                    advancedQuery?.let { query ->
                        SearchChatsDialog(
                            conversations = currentPage.scopedConversations,
                            currentConversationId = currentConversationId,
                            initialQuery = query,
                            onSelectConversation = { id ->
                                selectConversationCloseFirst(id)
                            },
                            onDismiss = { advancedQuery = null }
                        )
                    }
                }
            }
        }
    }
}
