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
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Group key of the pinned chats when grouping by workspace (can't clash with a folder name). */
internal const val PINNED_GROUP = "\u0000pinned"
internal const val NO_WORKSPACE_GROUP = "\u0000no_workspace"
private const val HISTORY_PREVIEW_LIMIT = 3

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
    fun append(chats: List<Conversation>, level: Int) {
        for (conv in chats) {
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
    if (agentFilter != null && agentFilter !in visibleAgents) agentFilter = null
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
    var workspaceListPosition by remember(isOpen, groupByWorkspace, showArchived, teamsOnly) {
        mutableStateOf<Pair<Int, Int>?>(null)
    }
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
    LaunchedEffect(workspaceHistory) {
        if (workspaceHistory != null) {
            // 详情数据首帧还没测量，强滚到 index 1 会让列表用旧高度定位，出现行重叠。
            // 从顶部进入，等布局稳定后再由用户滚动。
            listState.scrollToItem(0)
        } else if (workspaceListPosition != null) {
            val (index, offset) = workspaceListPosition!!
            workspaceListPosition = null
            listState.scrollToItem(index, offset)
        }
    }
    // The existing drawer search remains global, including when opened from a workspace.
    LaunchedEffect(searchActive) {
        if (searchActive && workspaceHistory != null) {
            workspaceListPosition = null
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
                    val topBarClearance = statusBarTop + 58.dp
                    val topEdgeHeight = statusBarTop + 72.dp
                    val bottomFadeHeight = 84.dp
                    val reducedMotion = AgclioDesign.reducedMotion
                    val density = LocalDensity.current
                    val hideBottomControlsThresholdPx = remember(density) { with(density) { 18.dp.toPx() } }
                    val showBottomControlsThresholdPx = remember(density) { with(density) { 24.dp.toPx() } }
                    var showBottomControls by remember { mutableStateOf(true) }
                    LaunchedEffect(isOpen, teamsOnly, workspaceHistory, showArchived, agentFilter) {
                        if (isOpen) showBottomControls = true
                    }
                    LaunchedEffect(listState, hideBottomControlsThresholdPx, showBottomControlsThresholdPx) {
                        var prevIndex = listState.firstVisibleItemIndex
                        var prevOffset = listState.firstVisibleItemScrollOffset
                        var accumDownPx = 0f
                        var accumUpPx = 0f
                        snapshotFlow {
                            Triple(
                                listState.firstVisibleItemIndex,
                                listState.firstVisibleItemScrollOffset,
                                listState.canScrollBackward
                            )
                        }.collect { (index, offset, canScrollBackward) ->
                            if (!canScrollBackward) {
                                showBottomControls = true
                                accumDownPx = 0f
                                accumUpPx = 0f
                            } else if (index > prevIndex || (index == prevIndex && offset > prevOffset)) {
                                val delta = if (index > prevIndex) hideBottomControlsThresholdPx else (offset - prevOffset).toFloat()
                                accumDownPx += delta
                                accumUpPx = 0f
                                if (accumDownPx >= hideBottomControlsThresholdPx) {
                                    showBottomControls = false
                                }
                            } else if (index < prevIndex || (index == prevIndex && offset < prevOffset)) {
                                val delta = if (index < prevIndex) showBottomControlsThresholdPx else (prevOffset - offset).toFloat()
                                accumUpPx += delta
                                accumDownPx = 0f
                                if (accumUpPx >= showBottomControlsThresholdPx) {
                                    showBottomControls = true
                                }
                            }
                            prevIndex = index
                            prevOffset = offset
                        }
                    }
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
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(top = topBarClearance, bottom = bottomFadeHeight),
                        modifier = Modifier.fillMaxSize().dsMaterialSource(isOpen).padding(horizontal = 16.dp)
                    ) {
                        item("history-intro") {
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
                        stickyHeader(key = "history-filters") {
                            ChatHistoryDrawerStickyHeader(
                                canvas = canvas,
                                colors = colors,
                                teamsOnly = teamsOnly,
                                selectedTeam = selectedTeam,
                                workspaceHistory = workspaceHistory,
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
                                    workspaceListPosition = null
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
                        } else {
                            if (workspaceHistory != null && groupByWorkspace) {
                                val detailChats = grouped[workspaceHistory!!.first].orEmpty()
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
                                    val detailTree = buildVisibleChatTree(detailChats, subagentsByParent, visibleExpandedParents)
                                    items(detailTree, key = { "detail-${it.conv.id}" }) { item ->
                                        Box(dsObjectItemMotion().fillMaxWidth()) {
                                            historyRow(item)
                                        }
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
                                    },
                                    onOpenWorkspaceHistory = { groupName, name ->
                                        workspaceListPosition = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                        workspaceHistory = groupName to name
                                    },
                                    card = card,
                                    colors = colors,
                                    historyRow = historyRow
                                )
                            }
                        }
                    }
                    // Pinned top progressive blur & floating chrome bar (stays fixed while list scrolls beneath).
                    Box(
                        Modifier.align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(topEdgeHeight)
                            .dsEdgeMaterial(
                                base = canvas,
                                edge = DsEdge.Top,
                                backdrop = isOpen,
                                solidFraction = 0.28f
                            )
                    )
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
                        onRequestKeyboardShow = { keyboard?.show() },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = statusBarTop + 12.dp, start = 16.dp, end = 16.dp)
                    )
                    AnimatedVisibility(
                        visible = showBottomControls,
                        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)),
                        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)),
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    ) {
                        Box(
                            Modifier.fillMaxWidth()
                                .height(bottomFadeHeight)
                                .dsFloatingChromeEdgeScrim(
                                    base = canvas,
                                    edge = DsEdge.Bottom
                                )
                        )
                    }
                    AnimatedVisibility(
                        visible = showBottomControls,
                        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleIn(
                                initialScale = 0.84f,
                                transformOrigin = TransformOrigin(0f, 1f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideInVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { it / 3 },
                        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleOut(
                                targetScale = 0.84f,
                                transformOrigin = TransformOrigin(0f, 1f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideOutVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { it / 3 },
                        modifier = Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 10.dp)
                    ) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Settings,
                            contentDescription = stringResource(R.string.chat_history_drawer_settings),
                            containerColor = card,
                            separatedSurface = true,
                            contentColor = colors.onSurface,
                            onClick = {
                                dismissKeyboard()
                                onOpenSettings()
                            }
                        )
                    }
                    AnimatedVisibility(
                        visible = showBottomControls,
                        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleIn(
                                initialScale = 0.84f,
                                transformOrigin = TransformOrigin(1f, 1f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideInVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { it / 3 },
                        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) +
                            scaleOut(
                                targetScale = 0.84f,
                                transformOrigin = TransformOrigin(1f, 1f),
                                animationSpec = AppMotion.Springs.snappy(reducedMotion)
                            ) +
                            slideOutVertically(animationSpec = AppMotion.Springs.snappy(reducedMotion)) { it / 3 },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 10.dp)
                    ) {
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
                            modifier = Modifier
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
