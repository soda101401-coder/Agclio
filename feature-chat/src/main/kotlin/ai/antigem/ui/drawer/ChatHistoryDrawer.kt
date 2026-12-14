package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsEdgeMaterial
import ai.antigem.ui.designsystem.dsFloatingChromeEdgeScrim
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.DsClearMaterialBackdrop
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.activity.compose.BackHandler
import ai.antigem.ui.designsystem.DsOverlayVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.DrawerState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Group key of the pinned chats when grouping by workspace (can't clash with a folder name). */
internal const val PINNED_GROUP = "\u0000pinned"
internal const val NO_WORKSPACE_GROUP = "\u0000no_workspace"
private const val HISTORY_PREVIEW_LIMIT = 3
private const val DETAIL_ENTRY_ROWS = 6

internal fun historyWorkspaceKey(conv: Conversation, pinnedIds: Set<String>): String = when {
    conv.id in pinnedIds -> PINNED_GROUP
    conv.cloudProjectId != null -> "cloud:${conv.cloudProjectId}"
    conv.paseoWorkspaceId != null -> "paseo:${conv.paseoWorkspaceId}"
    conv.workspaceUri.isNotBlank() -> "path:" + conv.workspaceUri.removePrefix("file://")
        .trimEnd('/').ifBlank { "/" }
    else -> NO_WORKSPACE_GROUP
}

internal fun historyWorkspaceLabel(key: String, conv: Conversation): String {
    val path = conv.workspaceUri.removePrefix("file://").trimEnd('/')
    return when (key) {
        PINNED_GROUP, NO_WORKSPACE_GROUP -> key
        "path:/" -> "/"
        else -> path.substringAfterLast('/').ifBlank { key.substringAfter(':') }
    }
}

internal fun historyWorkspaceDescription(key: String, conv: Conversation): String {
    val path = conv.workspaceUri.removePrefix("file://").trimEnd('/')
    return if (key.startsWith("path:")) key.removePrefix("path:")
        else listOf(path.takeIf { it.isNotBlank() }, key).filterNotNull().joinToString(" · ")
}

/** Pinned chats remain a separate section; workspaces and their root chats are newest first. */
internal fun historyOrderedGroups(
    chats: List<Conversation>, pinnedIds: Set<String>
): Map<String, List<Conversation>> = chats
    .sortedWith(compareByDescending<Conversation> { it.updatedAt }.thenBy { it.id })
    .groupBy { historyWorkspaceKey(it, pinnedIds) }
    .entries.sortedWith(compareByDescending<Map.Entry<String, List<Conversation>>> { it.key == PINNED_GROUP }
        .thenByDescending { it.value.first().updatedAt }.thenBy { it.key })
    .associate { it.key to it.value }

internal fun historyDefaultGroup(keys: Collection<String>): String? =
    keys.firstOrNull { it != PINNED_GROUP } ?: keys.firstOrNull()

internal fun <T> historyStableOrder(previous: List<T>, current: List<T>): List<T> {
    if (previous.isEmpty() || current.isEmpty()) return current
    val available = current.toSet()
    val existing = previous.filter { it in available }
    val seen = existing.toSet()
    return existing + current.filterNot { it in seen }
}

internal fun historyAncestorIds(conversations: List<Conversation>, selectedId: String?): List<String> {
    val byId = conversations.associateBy { it.id }
    val ancestors = mutableListOf<String>()
    val visited = mutableSetOf<String>()
    if (selectedId != null) visited.add(selectedId)
    var parent = selectedId?.let { byId[it]?.parentConversationId }
    while (parent != null && visited.add(parent)) {
        val conversation = byId[parent] ?: break
        ancestors.add(parent)
        parent = conversation.parentConversationId
    }
    return ancestors
}

internal fun historyPreviewChats(chats: List<Conversation>, selectedRootId: String?, showAll: Boolean): List<Conversation> {
    if (showAll) return chats
    if (chats.size <= HISTORY_PREVIEW_LIMIT) return chats
    val recent = chats.take(HISTORY_PREVIEW_LIMIT)
    return recent + listOfNotNull(chats.drop(HISTORY_PREVIEW_LIMIT).firstOrNull { it.id == selectedRootId })
}

internal data class VisibleChatTreeItem(
    val conv: Conversation,
    val depth: Int,
    val subagents: List<Conversation>,
    val isExpanded: Boolean
)

internal fun buildVisibleChatTree(
    rootChats: List<Conversation>,
    subagentsByParent: Map<String, List<Conversation>>,
    expandedParentIds: Set<String>,
    depth: Int = 0
): List<VisibleChatTreeItem> {
    val result = mutableListOf<VisibleChatTreeItem>()
    val visited = HashSet<String>()
    fun append(chats: List<Conversation>, level: Int) {
        if (level > 32) return
        for (conv in chats) {
            if (!visited.add(conv.id)) continue
            val children = subagentsByParent[conv.id].orEmpty()
            val isExpanded = conv.id in expandedParentIds
            result.add(VisibleChatTreeItem(conv, level, children, isExpanded))
            if (isExpanded && children.isNotEmpty()) append(children, level + 1)
        }
    }
    append(rootChats, depth)
    return result
}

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
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = emptySet(),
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
    showExitConfirmDialog: Boolean = false,
    onDismissExit: () -> Unit = {}
) {
    var searchQuery by remember { mutableStateOf("") }
    var advancedQuery by remember { mutableStateOf<String?>(null) }
    var searchActive by remember { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val dismissKeyboard: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    LaunchedEffect(isOpen) {
        if (!isOpen) {
            dismissKeyboard()
            searchActive = false
            if (searchQuery.isNotEmpty()) {
                searchQuery = ""
                onSearchQueryChange("")
            }
            advancedQuery = null
        }
    }
    var instanceToTerminate by remember {
        mutableStateOf<Pair<ai.antigem.data.remote.AgyActiveInstance, String>?>(
            null
        )
    }
    var conversationToDelete by remember { mutableStateOf<Conversation?>(null) }
    var isInitialGracePeriod by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(3500)
        isInitialGracePeriod = false
    }
    val context = LocalContext.current
    // pinned chats (app level, by conversation id) sit at the top of the list
    remember { ai.antigem.data.preferences.PinnedChats.init(context) }
    val pinnedIds by ai.antigem.data.preferences.PinnedChats.ids.collectAsState()

    var teamsOnly by remember { mutableStateOf(false) }
    var selectedTeamId by remember { mutableStateOf<String?>(null) }
    val teams = remember(paseoAgents) { buildPaseoTeams(paseoAgents) }
    val selectedTeam = teams.firstOrNull { it.root.id == selectedTeamId }
    LaunchedEffect(teamsOnly) { if (!teamsOnly) selectedTeamId = null }
    LaunchedEffect(paseoEnabled) { if (!paseoEnabled) { teamsOnly = false; selectedTeamId = null } }
    var agentFilter by remember { mutableStateOf<ai.antigem.domain.model.AgentKind?>(null) }
    val visibleAgents = remember(enabledAgents, conversations) {
        val base = if (enabledAgents.isNotEmpty()) enabledAgents else conversations.map { it.agent }.distinct().toSet()
        ai.antigem.domain.model.AgentKind.entries.filter { it in base }
    }
    LaunchedEffect(agentFilter, visibleAgents) { if (agentFilter != null && agentFilter !in visibleAgents) agentFilter = null }
    // archived chats, sub-agent chats included when a parent up the chain is archived (they move with it)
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
    val scopedConversations = remember(conversations, agentFilter, showArchived, archivedIds) {
        conversations.filter {
            (it.id in archivedIds) == showArchived &&
                (agentFilter == null || !it.paseo && it.agent == agentFilter)
        }
    }
    val filtered = remember(scopedConversations, searchQuery) {
        if (searchQuery.isBlank()) scopedConversations
        else scopedConversations.filter {
            it.title.contains(searchQuery, ignoreCase = true) ||
                    (it.subagentRole?.contains(searchQuery, ignoreCase = true) == true)
        }
    }

    val (subagentsByParent, rootChats) = remember(filtered) {
        val ids = filtered.mapTo(HashSet()) { it.id }
        val (children, roots) = filtered.partition { conv ->
            val parentId = conv.parentConversationId
            parentId != null && parentId != conv.id && parentId in ids
        }
        children.groupBy { it.parentConversationId!! } to roots
    }
    val topLevelChats = remember(groupByWorkspace, rootChats, pinnedIds) {
        if (groupByWorkspace) rootChats else rootChats.sortedByDescending { it.id in pinnedIds }
    }

    var expandedParentIds by remember { mutableStateOf(setOf<String>()) }

    // Selection reveals ancestors, but opening a parent never expands its own children.
    val selectedAncestors = remember(filtered, currentConversationId) {
        historyAncestorIds(filtered, currentConversationId)
    }
    val selectedRootId = selectedAncestors.lastOrNull() ?: currentConversationId

    // Re-rank on drawer entry or filter change; keep positions stable while browsing.
    val rankedGroups = remember(groupByWorkspace, rootChats, pinnedIds) {
        if (groupByWorkspace) historyOrderedGroups(rootChats, pinnedIds) else emptyMap()
    }
    var groupOrder by remember(isOpen, agentFilter, showArchived, teamsOnly, searchQuery, groupByWorkspace) {
        mutableStateOf(emptyList<String>())
    }
    var chatOrder by remember(isOpen, agentFilter, showArchived, teamsOnly, searchQuery, groupByWorkspace) {
        mutableStateOf(emptyMap<String, List<String>>())
    }
    val groupKeys = rankedGroups.keys
    val chatKeys = remember(rankedGroups) {
        rankedGroups.mapValues { (_, chats) -> chats.map { it.id }.toSet() }
    }
    val grouped = remember(rankedGroups, groupOrder, chatOrder) {
        historyStableOrder(groupOrder, groupKeys.toList()).sortedByDescending { it == PINNED_GROUP }
            .associateWith { key ->
                val chats = rankedGroups.getValue(key)
                val previous = chatOrder[key].orEmpty()
                if (previous.isEmpty()) chats else {
                    val byId = chats.associateBy { it.id }
                    historyStableOrder(previous, chats.map { it.id }).mapNotNull(byId::get)
                }
            }
    }
    LaunchedEffect(isOpen, groupByWorkspace, agentFilter, showArchived, teamsOnly, searchQuery, groupKeys, chatKeys) {
        if (isOpen && groupByWorkspace) {
            groupOrder = grouped.keys.toList()
            chatOrder = grouped.mapValues { (_, chats) -> chats.map { it.id } }
        }
    }
    val groupLabels = remember(grouped) {
        grouped.mapValues { (key, chats) -> historyWorkspaceLabel(key, chats.first()) }
    }
    val duplicateLabels = remember(groupLabels) {
        groupLabels.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    }
    var manualOpenGroups by remember(isOpen, showArchived, teamsOnly, groupByWorkspace) {
        mutableStateOf<Set<String>?>(null)
    }
    val openGroups = manualOpenGroups ?: setOfNotNull(historyDefaultGroup(grouped.keys))
    var workspaceHistory by remember(isOpen, groupByWorkspace, showArchived, teamsOnly) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var renderedWorkspaceHistory by remember(isOpen, groupByWorkspace, showArchived, teamsOnly) {
        mutableStateOf<Pair<String, String>?>(null)
    }
    var detailEnterGeneration by remember(isOpen, groupByWorkspace, showArchived, teamsOnly) {
        mutableIntStateOf(0)
    }
    val detailProgress = remember(isOpen, groupByWorkspace, showArchived, teamsOnly) {
        Animatable(0f)
    }
    val drawerCoroutineScope = rememberCoroutineScope()
    LaunchedEffect(currentConversationId, selectedAncestors) {
        expandedParentIds = expandedParentIds + selectedAncestors
    }
    var workspaceDetails by remember(isOpen) { mutableStateOf<Triple<String, String, String?>?>(null) }

    val searching = searchQuery.isNotBlank()
    val visibleExpandedParents = if (searching) expandedParentIds + subagentsByParent.keys else expandedParentIds

    val instancesByConversation = remember(activeInstances) {
        buildMap {
            for (instance in activeInstances) {
                if (instance.conversationId !in this) put(instance.conversationId, instance)
            }
        }
    }
    val historyRow: @Composable (VisibleChatTreeItem) -> Unit = { item ->
        val conv = item.conv
        val isSelected = conv.id == currentConversationId
        val activeInst = instancesByConversation[conv.id]
        val phase = runStates[conv.id]?.phase?.takeUnless { it == AgentRunPhase.IDLE }
        val isActivelyRunning = phase?.isActive
            ?: (conv.isRunning && (systemConnectionState.isHubOnline || conv.agent != ai.antigem.domain.model.AgentKind.AGY))
        val isScheduledOrBackground = phase == null && systemConnectionState.isHubOnline &&
            !isActivelyRunning && (conv.notFullyIdle || conv.hasActivity || activeInst != null)

        ChatHistoryItemRow(
            conv = conv,
            showAgentLogo = agentFilter == null,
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

    val listState = rememberLazyListState()

    LaunchedEffect(isOpen, searchQuery, agentFilter, teamsOnly, showArchived, groupByWorkspace) {
        if (isOpen && listState.firstVisibleItemIndex > 0) listState.scrollToItem(0)
    }
    val reducedMotionForTransition = AgclioDesign.reducedMotion
    LaunchedEffect(workspaceHistory) {
        val target = workspaceHistory
        if (target != null) {
            renderedWorkspaceHistory = target
            detailEnterGeneration += 1
            if (reducedMotionForTransition) {
                detailProgress.snapTo(1f)
            } else {
                detailProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = AppMotion.Durations.EMPHASIZED,
                        easing = AppMotion.Easings.PagePush
                    )
                )
            }
        } else if (renderedWorkspaceHistory != null) {
            if (detailProgress.value > 0.001f) {
                if (reducedMotionForTransition) {
                    detailProgress.snapTo(0f)
                } else {
                    detailProgress.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(
                            durationMillis = AppMotion.Durations.EMPHASIZED,
                            easing = AppMotion.Easings.PagePush
                        )
                    )
                }
            }
            renderedWorkspaceHistory = null
        }
    }
    // The existing drawer search remains global, including when opened from a workspace.
    LaunchedEffect(searchActive) {
        if (searchActive && workspaceHistory != null) {
            workspaceHistory = null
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
        focusManager.clearFocus(force = true)
        keyboard?.hide()
        searchActive = false
        searchQuery = ""
        advancedQuery = null
        onSearchQueryChange("")
    }
    BackHandler(enabled = isOpen && !searchActive && teamsOnly) {
        if (selectedTeamId != null) selectedTeamId = null else teamsOnly = false
    }
    BackHandler(enabled = isOpen && !searchActive && !teamsOnly && workspaceHistory != null) {
        workspaceHistory = null
    }
    val colors = MaterialTheme.colorScheme
    val canvas = dsGroupedCanvasColor()
    val card = dsGroupedCardColor()
    ModalDrawerSheet(
        drawerState = drawerState,
        modifier = modifier.fillMaxWidth(),
        drawerShape = RectangleShape,
        drawerContainerColor = canvas,
        drawerContentColor = colors.onBackground,
        drawerTonalElevation = 0.dp,
        windowInsets = DrawerDefaults.windowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
    ) {
        MaterialTheme(colorScheme = colors) {
            DsMaterialHost(enabled = isOpen) {
                Box(Modifier.fillMaxSize().imePadding()) {
                    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                    val reducedMotion = AgclioDesign.reducedMotion
                    val density = LocalDensity.current
                    val topBarHideOffsetPx = remember(density) { with(density) { 54.dp.toPx() } }
                    val topBarShowOffsetPx = remember(density) { with(density) { 68.dp.toPx() } }
                    var showTopBar by remember { mutableStateOf(true) }
                    LaunchedEffect(listState, topBarHideOffsetPx, topBarShowOffsetPx) {
                        androidx.compose.runtime.snapshotFlow {
                            if (listState.firstVisibleItemIndex >= 1) {
                                Int.MIN_VALUE
                            } else {
                                listState.layoutInfo.visibleItemsInfo
                                    .firstOrNull { it.key == "history-filters" }
                                    ?.offset ?: Int.MAX_VALUE
                            }
                        }.collect { offset ->
                            showTopBar = when {
                                offset == Int.MIN_VALUE -> false
                                offset == Int.MAX_VALUE -> true
                                showTopBar -> offset > topBarHideOffsetPx
                                else -> offset > topBarShowOffsetPx
                            }
                        }
                    }
                    val topBarVisible = (searchActive && isOpen) || (workspaceHistory == null && showTopBar)
                    val topEdgeHeight by animateDpAsState(
                        targetValue = if (topBarVisible) statusBarTop + 72.dp else statusBarTop + 10.dp,
                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
                        label = "drawer_top_edge_height"
                    )
                    val bottomFadeHeight = 84.dp
                    val isEngineConnecting = agyEnabled && (systemConnectionState.status == ai.antigem.data.remote.SystemStatus.STARTING ||
                            systemConnectionState.status == ai.antigem.data.remote.SystemStatus.ACQUIRING_CSRF ||
                            (systemConnectionState.status == ai.antigem.data.remote.SystemStatus.OFFLINE && isInitialGracePeriod)) && conversations.isEmpty()
                    val agyCanSync = agyEnabled &&
                        (agentFilter == null || agentFilter == AgentKind.AGY) &&
                        systemConnectionState.status == ai.antigem.data.remote.SystemStatus.READY
                    val showSkeleton =
                        (isLoading || (agyCanSync && !hasReceivedInitialSync)) && conversations.isEmpty() && errorMessage.isNullOrBlank()

                    val state = when {
                        isEngineConnecting -> "engine_warming"
                        showSkeleton -> "loading"
                        !errorMessage.isNullOrBlank() && filtered.isEmpty() -> "error"
                        filtered.isEmpty() -> "empty"
                        else -> "content"
                    }
                    val drawerSourceModifier = Modifier.fillMaxSize().dsMaterialSource(isOpen)
                    var drawerWidthPx by remember { mutableIntStateOf(0) }
                    val systemEdgeGuardPx = remember(density) { with(density) { 24.dp.toPx() } }
                    val swipePopVelocityPx = remember(density) { with(density) { 720.dp.toPx() } }
                    DsClearMaterialBackdrop {
                    Box(
                        modifier = drawerSourceModifier.onSizeChanged { drawerWidthPx = it.width }
                    ) {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(top = statusBarTop, bottom = bottomFadeHeight),
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    val p = detailProgress.value
                                    if (p > 0.001f && !reducedMotion) {
                                        translationX = -0.28f * p * size.width
                                    }
                                }
                                .padding(horizontal = 16.dp)
                        ) {
                            item("history-intro") {
                                Column(Modifier.fillMaxWidth()) {
                                    val titleAlpha by animateFloatAsState(
                                        targetValue = if (searchActive && isOpen) 0f else 1f,
                                        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
                                        label = "drawer_brand_title_alpha"
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 12.dp)
                                            .defaultMinSize(minHeight = 46.dp),
                                        contentAlignment = Alignment.CenterStart
                                    ) {
                                        Text(
                                            text = stringResource(R.string.app_name),
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier
                                                .padding(
                                                    start = AgclioDesign.sizes.topBarCircleButton + 8.dp,
                                                    end = AgclioDesign.sizes.topBarCircleButton * 2 + 16.dp
                                                )
                                                .graphicsLayer { alpha = titleAlpha }
                                        )
                                    }
                                    ChatHistoryDrawerShortcuts(
                                    paseoEnabled = paseoEnabled,
                                    teamsOnly = teamsOnly,
                                    onProjects = {
                                        dismissKeyboard()
                                        searchActive = false
                                        onProjects()
                                    },
                                    onToggleTeams = {
                                        dismissKeyboard()
                                        agentFilter = null
                                        teamsOnly = !teamsOnly
                                        selectedTeamId = null
                                        if (teamsOnly) onRefreshTeams()
                                        if (showArchived) onToggleShowArchived(false)
                                    },
                                    onTerminal = {
                                        dismissKeyboard()
                                        onTerminal()
                                    },
                                    onFiles = onFiles?.let { openFiles ->
                                        {
                                            dismissKeyboard()
                                            openFiles()
                                        }
                                    },
                                    onOpenUnifiedHistory = onOpenUnifiedHistory?.let { openUnified ->
                                        {
                                            dismissKeyboard()
                                            openUnified()
                                        }
                                    }
                                )
                                }
                            }
                            stickyHeader(key = "history-filters") {
                                ChatHistoryDrawerStickyHeader(
                                    canvas = canvas,
                                    colors = colors,
                                    teamsOnly = teamsOnly,
                                    selectedTeam = selectedTeam,
                                    workspaceHistory = null,
                                    showArchived = showArchived,
                                    searching = searching,
                                    groupByWorkspace = groupByWorkspace,
                                    expandedParentIds = expandedParentIds,
                                    visibleAgents = visibleAgents,
                                    agentFilter = agentFilter,
                                    grouped = grouped,
                                    openGroups = openGroups,
                                    onBackFromTeams = {
                                        if (selectedTeamId != null) selectedTeamId = null else teamsOnly = false
                                    },
                                    onBackFromWorkspace = { workspaceHistory = null },
                                    onCollapseAllParents = { expandedParentIds = emptySet() },
                                    onToggleShowArchived = {
                                        workspaceHistory = null
                                        teamsOnly = false
                                        onToggleShowArchived(!showArchived)
                                    },
                                    onSelectAgentFilter = { agent ->
                                        teamsOnly = false
                                        agentFilter = agent
                                    },
                                    onToggleAllWorkspaces = { anyOpen ->
                                        manualOpenGroups = if (anyOpen) emptySet() else grouped.keys.toSet()
                                        if (anyOpen) expandedParentIds = emptySet()
                                    }
                                )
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
                            } else if (state != "content") {
                                item("history-state") {
                                    Box(dsObjectItemMotion().fillMaxWidth()) {
                                        ChatHistoryDrawerStatusView(
                                            state = state,
                                            searchQuery = searchQuery,
                                            showArchived = showArchived,
                                            errorMessage = errorMessage,
                                            onRetry = onRetry
                                        )
                                    }
                                }
                            } else if (!groupByWorkspace) {
                                val visibleTree =
                                    buildVisibleChatTree(topLevelChats, subagentsByParent, visibleExpandedParents)
                                val firstPinnedId = visibleTree.firstOrNull {
                                    it.depth == 0 && it.conv.id in pinnedIds
                                }?.conv?.id
                                items(visibleTree, key = { it.conv.id }) { item ->
                                    Column(dsObjectItemMotion().fillMaxWidth()) {
                                        if (item.conv.id == firstPinnedId) {
                                            Text(
                                                stringResource(R.string.upgrade_201_chat_pinned), modifier = Modifier.padding(start = 10.dp, top = 9.dp, bottom = 3.dp),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.onSurfaceVariant
                                            )
                                        }
                                        historyRow(item)
                                    }
                                }
                            } else {
                                chatHistoryWorkspaceGroupsSection(
                                    grouped = grouped,
                                    openGroups = openGroups,
                                    searching = searching,
                                    showArchived = showArchived,
                                    selectedRootId = selectedRootId,
                                    groupLabels = groupLabels,
                                    duplicateLabels = duplicateLabels,
                                    subagentsByParent = subagentsByParent,
                                    visibleExpandedParents = visibleExpandedParents,
                                    onToggleGroupOpen = { groupName, isOpenGroup ->
                                        manualOpenGroups = if (isOpenGroup) openGroups - groupName
                                            else openGroups + groupName
                                    },
                                    onShowWorkspaceDetails = { workspaceDetails = it },
                                    onArchiveWorkspace = claudeActions?.let { actions ->
                                        { ids, targetArchived, workspaceLabel ->
                                            // Keep the accepted action alive when the lazy row scrolls away.
                                            drawerCoroutineScope.launch {
                                                delay(AppMotion.Durations.resolve(AppMotion.Durations.FAST, reducedMotion).toLong())
                                                ids.forEach { id -> actions.archive(id, targetArchived) }
                                                val msgRes = if (targetArchived) {
                                                    R.string.chat_history_drawer_workspace_archived
                                                } else {
                                                    R.string.chat_history_drawer_workspace_unarchived
                                                }
                                                AppToastHelper.showNotice(
                                                    message = context.getString(msgRes, workspaceLabel),
                                                    type = ChatToastType.SUCCESS,
                                                    actionLabel = context.getString(R.string.browser_screen_undo),
                                                    onAction = {
                                                        ids.forEach { id -> actions.archive(id, !targetArchived) }
                                                    },
                                                    dedupeKey = "ws_archive_${ids.firstOrNull().orEmpty()}"
                                                )
                                            }
                                        }
                                    },
                                    onOpenWorkspaceHistory = { groupName, name ->
                                        workspaceHistory = groupName to name
                                    },
                                    card = card,
                                    colors = colors,
                                    historyRow = historyRow
                                )
                            }
                        }

                        val activeDetail = renderedWorkspaceHistory
                        if (activeDetail != null && groupByWorkspace && !teamsOnly) {
                            if (detailProgress.value > 0.001f) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.10f * detailProgress.value))
                                )
                            }
                            val detailListState = remember(activeDetail.first) { LazyListState() }
                            val detailChats = grouped[activeDetail.first].orEmpty()
                            val detailTree = remember(detailChats, subagentsByParent, visibleExpandedParents) {
                                buildVisibleChatTree(detailChats, subagentsByParent, visibleExpandedParents)
                            }
                            val detailEnterKey = "${activeDetail.first}:$detailEnterGeneration"
                            val detailRowMotion = rememberDetailRowMotion(detailEnterKey, detailTree, reducedMotion)
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        translationX = if (reducedMotion) 0f else (1f - detailProgress.value) * size.width
                                    }
                                    .background(canvas)
                                    .drawWithContent {
                                        drawContent()
                                        val p = detailProgress.value
                                        if (p in 0.005f..0.995f) {
                                            drawLine(
                                                color = colors.outlineVariant.copy(alpha = 0.48f),
                                                start = Offset(0f, 0f),
                                                end = Offset(0f, size.height),
                                                strokeWidth = 1.dp.toPx()
                                            )
                                        }
                                    }
                                    .pointerInput(activeDetail.first, drawerWidthPx, systemEdgeGuardPx, swipePopVelocityPx, reducedMotion) {
                                        val velocityTracker = VelocityTracker()
                                        var trackingBack = false
                                        var dragPx = 0f
                                        detectHorizontalDragGestures(
                                            onDragStart = { startOffset ->
                                                velocityTracker.resetTracking()
                                                trackingBack = startOffset.x >= systemEdgeGuardPx && drawerWidthPx > 0
                                                dragPx = 0f
                                            },
                                            onHorizontalDrag = { change, dragAmount ->
                                                if (!trackingBack) return@detectHorizontalDragGestures
                                                if (dragAmount > 0f || dragPx > 0f) {
                                                    change.consume()
                                                    dragPx = (dragPx + dragAmount).coerceAtLeast(0f)
                                                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                                                    if (!reducedMotion) {
                                                        val width = drawerWidthPx.toFloat().coerceAtLeast(1f)
                                                        val nextProgress = (1f - dragPx / width).coerceIn(0f, 1f)
                                                        drawerCoroutineScope.launch {
                                                            detailProgress.snapTo(nextProgress)
                                                        }
                                                    }
                                                }
                                            },
                                            onDragEnd = {
                                                if (!trackingBack || dragPx <= 0f) {
                                                    trackingBack = false
                                                    dragPx = 0f
                                                    return@detectHorizontalDragGestures
                                                }
                                                val width = drawerWidthPx.toFloat().coerceAtLeast(1f)
                                                val velocityX = velocityTracker.calculateVelocity().x
                                                val shouldPop = dragPx > width * 0.32f || velocityX > swipePopVelocityPx
                                                trackingBack = false
                                                dragPx = 0f
                                                drawerCoroutineScope.launch {
                                                    if (shouldPop) {
                                                        if (reducedMotion) {
                                                            detailProgress.snapTo(0f)
                                                        } else {
                                                            val remainingMs = (AppMotion.Durations.EMPHASIZED * detailProgress.value)
                                                                .toInt()
                                                                .coerceIn(AppMotion.Durations.MICRO, AppMotion.Durations.EMPHASIZED)
                                                            detailProgress.animateTo(
                                                                targetValue = 0f,
                                                                animationSpec = tween(
                                                                    durationMillis = remainingMs,
                                                                    easing = AppMotion.Easings.PagePush
                                                                )
                                                            )
                                                        }
                                                        workspaceHistory = null
                                                        renderedWorkspaceHistory = null
                                                    } else if (!reducedMotion) {
                                                        detailProgress.animateTo(
                                                            targetValue = 1f,
                                                            animationSpec = AppMotion.Springs.snappy(reducedMotion)
                                                        )
                                                    }
                                                }
                                            },
                                            onDragCancel = {
                                                if (!reducedMotion && trackingBack && dragPx > 0f) {
                                                    drawerCoroutineScope.launch {
                                                        detailProgress.animateTo(
                                                            targetValue = 1f,
                                                            animationSpec = AppMotion.Springs.snappy(reducedMotion)
                                                        )
                                                    }
                                                }
                                                trackingBack = false
                                                dragPx = 0f
                                            }
                                        )
                                    }
                            ) {
                                LazyColumn(
                                    state = detailListState,
                                    contentPadding = PaddingValues(top = statusBarTop, bottom = bottomFadeHeight),
                                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)
                                ) {
                                    stickyHeader(key = "detail-filters") {
                                        ChatHistoryDrawerStickyHeader(
                                            canvas = canvas,
                                            colors = colors,
                                            teamsOnly = false,
                                            selectedTeam = null,
                                            workspaceHistory = activeDetail,
                                            showArchived = showArchived,
                                            searching = searching,
                                            groupByWorkspace = true,
                                            expandedParentIds = expandedParentIds,
                                            visibleAgents = visibleAgents,
                                            agentFilter = agentFilter,
                                            grouped = grouped,
                                            openGroups = openGroups,
                                            onBackFromTeams = {},
                                            onBackFromWorkspace = { workspaceHistory = null },
                                            onCollapseAllParents = { expandedParentIds = emptySet() },
                                            onToggleShowArchived = {
                                                workspaceHistory = null
                                                teamsOnly = false
                                                onToggleShowArchived(!showArchived)
                                            },
                                            onSelectAgentFilter = { agent ->
                                                teamsOnly = false
                                                agentFilter = agent
                                            },
                                            onToggleAllWorkspaces = {}
                                        )
                                    }
                                    if (detailChats.isEmpty()) {
                                        item("workspace-history-empty") {
                                            Box(dsObjectItemMotion().fillMaxWidth()) {
                                                DsEmptyState(
                                                    icon = DsIconKind.Chat.vector,
                                                    title = stringResource(R.string.chat_history_drawer_no_recent_chats)
                                                )
                                            }
                                        }
                                    } else {
                                        items(detailTree, key = { "detail-${it.conv.id}" }) { item ->
                                            val entry = detailRowMotion[item.conv.id] ?: Modifier
                                            Box(dsObjectItemMotion().fillMaxWidth().then(entry)) {
                                                historyRow(item)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                    // Pinned top progressive blur & floating chrome bar: stays fixed over shortcuts, retracts when chats header arrives.
                    Box(
                        Modifier.align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(topEdgeHeight.coerceAtLeast(0.dp))
                            .dsEdgeMaterial(
                                base = canvas,
                                edge = DsEdge.Top,
                                backdrop = isOpen,
                                solidFraction = if (topBarVisible) 0.28f else 0f
                            )
                    )
                    DsOverlayVisibility(
                        visible = topBarVisible,
                        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleIn(
                                initialScale = 0.88f,
                                transformOrigin = TransformOrigin(0.5f, 0f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideInVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { -it / 2 },
                        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleOut(
                                targetScale = 0.88f,
                                transformOrigin = TransformOrigin(0.5f, 0f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideOutVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { -it / 2 },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = statusBarTop + 12.dp, start = 16.dp, end = 16.dp)
                    ) {
                        ChatHistoryDrawerTopBar(
                            isOpen = isOpen,
                            searchActive = searchActive,
                            searchQuery = searchQuery,
                            searchFocusRequester = searchFocusRequester,
                            card = card,
                            colors = colors,
                            onSearchQueryChange = {
                                searchQuery = it
                                onSearchQueryChange(it)
                            },
                            onSearchFocusChange = { searchFocused = it },
                            onSubmitSearch = {
                                focusManager.clearFocus(force = true)
                                keyboard?.hide()
                                searchActive = false
                                if (!teamsOnly) advancedQuery = searchQuery
                            },
                            onClearSearch = {
                                focusManager.clearFocus(force = true)
                                keyboard?.hide()
                                searchQuery = ""
                                onSearchQueryChange("")
                                searchActive = false
                            },
                            onOpenSearch = { if (isOpen) searchActive = true },
                            onAccounts = {
                                dismissKeyboard()
                                onAccounts()
                            },
                            onClose = {
                                dismissKeyboard()
                                onClose()
                            },
                            onRequestKeyboardShow = { keyboard?.show() }
                        )
                    }
                    Box(
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(bottomFadeHeight)
                            .dsFloatingChromeEdgeScrim(
                                base = canvas,
                                edge = DsEdge.Bottom
                            )
                    )
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Settings,
                        contentDescription = stringResource(R.string.chat_history_drawer_settings),
                        containerColor = card,
                        separatedSurface = true,
                        contentColor = colors.onSurface,
                        onClick = {
                            dismissKeyboard()
                            onOpenSettings()
                        },
                        modifier = Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 10.dp)
                    )
                    val newChatInteraction = remember { MutableInteractionSource() }
                    Surface(
                        onClick = {
                            dismissKeyboard()
                            onNewChat()
                        },
                        interactionSource = newChatInteraction,
                        shape = CircleShape,
                        color = dsHighContrastFill(),
                        contentColor = dsOnHighContrastFill(),
                        modifier = Modifier.align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 10.dp)
                            .pressScaleFeedback(newChatInteraction)
                            .heightIn(min = AgclioDesign.sizes.topBarCircleButton)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Edit,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = stringResource(R.string.chat_history_drawer_new_chat_short),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                    advancedQuery?.let { query ->
                        SearchChatsDialog(
                            conversations = scopedConversations,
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

/** Claude-specific chat actions for the sidebar (Claude chats are loaded and renamed through the bridge). */
class ClaudeDrawerActions(
    val loadMessages: suspend (String) -> List<ai.antigem.domain.model.ChatMessage>,
    val rename: (String, String) -> Unit,
    /** Stops the chat's process (when idle) so its next message starts one with the current provider settings; the callback gets a message. */
    val restart: (String, (String) -> Unit) -> Unit,
    /** Archives (true) or unarchives (false) a chat of any agent. */
    val archive: (String, Boolean) -> Unit = { _, _ -> },
    val exportOpenCode: (suspend (String, Boolean) -> Result<String>)? = null,
    val moveOpenCode: ((String) -> Unit)? = null,
    val markUnread: ((String) -> Unit)? = null
)

/** Own the opening stagger at page level, so reordering or recycling rows never restarts it. */
@Composable
private fun rememberDetailRowMotion(
    enterKey: String,
    rows: List<VisibleChatTreeItem>,
    reducedMotion: Boolean
): Map<String, Modifier> {
    val progressById = remember(enterKey) {
        rows.take(DETAIL_ENTRY_ROWS).associate { it.conv.id to Animatable(if (reducedMotion) 1f else 0f) }
    }
    LaunchedEffect(enterKey, reducedMotion) {
        progressById.values.forEachIndexed { index, progress ->
            if (reducedMotion) {
                progress.snapTo(1f)
            } else if (progress.value < 1f) {
                launch {
                    progress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = AppMotion.Durations.FAST,
                            delayMillis = index * (AppMotion.Durations.MICRO / DETAIL_ENTRY_ROWS),
                            easing = AppMotion.Easings.PagePush
                        )
                    )
                }
            }
        }
    }
    return remember(progressById, reducedMotion) {
        if (reducedMotion) emptyMap() else progressById.mapValues { (_, progress) ->
            Modifier.graphicsLayer {
                alpha = progress.value
                translationY = (1f - progress.value) * 8.dp.toPx()
            }
        }
    }
}
