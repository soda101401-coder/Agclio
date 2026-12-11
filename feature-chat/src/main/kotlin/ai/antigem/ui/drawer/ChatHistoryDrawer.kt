package ai.antigem.ui.drawer

import ai.antigem.navigation.appPredictiveBackForeground
import ai.antigem.navigation.rememberAppPredictiveBackProgress
import androidx.activity.compose.BackHandler
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.dsEdgeMaterial
import ai.antigem.ui.designsystem.dsMaterialSource

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.label
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import android.util.Log
import kotlinx.coroutines.Dispatchers
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.FolderOff
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import androidx.compose.material.icons.outlined.Code
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsPillSearchField
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.material.icons.outlined.Share
import ai.antigem.ui.components.ConversationExportHelper
import ai.antigem.ui.components.ConversationShareHelper
import ai.antigem.ui.components.DrawerEngineWarmingUpView
import ai.antigem.ui.components.SidebarChatListSkeleton
import kotlinx.coroutines.launch
import java.util.*

/** Group key of the pinned chats when grouping by workspace (can't clash with a folder name). */
private const val PINNED_GROUP = "\u0000pinned"
private const val NO_WORKSPACE_GROUP = "\u0000no_workspace"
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
    LaunchedEffect(isOpen) {
        if (!isOpen) {
            if (searchFocused) {
                focusManager.clearFocus(force = true)
                keyboard?.hide()
            }
            searchActive = false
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
    var swipedWorkspaceKey by remember(isOpen) { mutableStateOf<String?>(null) }
    val workspaceClipboard = LocalClipboardManager.current
    val copyPathLabel = stringResource(R.string.project_context_copy_path)
    val projectInstructionsLabel = stringResource(R.string.project_context_title)
    workspaceDetails?.let { (name, description, localPath) ->
        val canOpenInstructions = localPath != null && onOpenProjectInstructions != null
        DsConfirmDialog(
            title = name,
            message = description,
            confirmLabel = if (canOpenInstructions) projectInstructionsLabel else copyPathLabel,
            dismissLabel = stringResource(android.R.string.cancel),
            onConfirm = {
                workspaceDetails = null
                if (canOpenInstructions) {
                    onOpenProjectInstructions?.invoke(localPath!!)
                } else {
                    workspaceClipboard.setText(AnnotatedString(description))
                }
            },
            onDismiss = { workspaceDetails = null },
            content = if (canOpenInstructions) {
                {
                    DsButton(
                        text = copyPathLabel,
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Copy,
                        onClick = {
                            workspaceClipboard.setText(AnnotatedString(description))
                            workspaceDetails = null
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else null
        )
    }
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
    val scope = rememberCoroutineScope()

    LaunchedEffect(isOpen, searchQuery, agentFilter, teamsOnly, showArchived, groupByWorkspace) {
        if (isOpen && listState.firstVisibleItemIndex > 0) listState.scrollToItem(1)
    }
    LaunchedEffect(workspaceHistory) {
        if (workspaceHistory != null) {
            listState.scrollToItem(1)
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

    if (instanceToTerminate != null) {
        val (inst, title) = instanceToTerminate!!
        DsConfirmDialog(
            title = stringResource(R.string.chat_history_drawer_active_cli_process),
            confirmLabel = stringResource(R.string.chat_history_drawer_terminate_free_ram),
            dismissLabel = stringResource(R.string.chat_history_drawer_keep_running),
            onConfirm = {
                onTerminateInstance(inst.conversationId)
                instanceToTerminate = null
            },
            onDismiss = { instanceToTerminate = null },
            message = stringResource(R.string.chat_history_drawer_a_live_antigravity_cli_process_is_running),
            destructive = true
        ) {
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.sm),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(stringResource(R.string.chat_history_drawer_chat, title.toString()), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.chat_history_drawer_model, inst.model.toString()), fontSize = 12.sp)
                    Text(stringResource(R.string.chat_history_drawer_uptime_s, inst.uptimeSeconds.toString()), fontSize = 12.sp)
                    if (inst.pid > 0) {
                        Text(stringResource(R.string.connection_status_badge_pid, inst.pid.toString()), fontSize = 12.sp)
                    }
                }
            }
            Text(
                text = stringResource(R.string.chat_history_drawer_terminate_this_instance_to_immediately_free_ram),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showExitConfirmDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.chat_history_drawer_exit_agclio),
            confirmLabel = stringResource(R.string.chat_history_drawer_exit_app),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                onDismissExit()
                try {
                    ai.antigem.data.remote.DataUiBridge.stopForegroundService?.invoke(context)
                } catch (e: Exception) {
                    Log.e("ChatHistoryDrawer", "Error stopping service", e)
                    try {
                        ai.antigem.data.local.LocalServerManager.forceKillAll()
                    } catch (_: Exception) {
                    }
                    try {
                        ai.antigem.data.local.LocalTerminalManager.closeAll()
                    } catch (_: Exception) {
                    }
                    (context as? android.app.Activity)?.finishAffinity()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(0)
                }
                try {
                    (context as? android.app.Activity)?.finishAffinity()
                } catch (e: Exception) {
                    Log.e("ChatHistoryDrawer", "Error finishing activity", e)
                }
            },
            onDismiss = { onDismissExit() },
            message = stringResource(R.string.chat_history_drawer_do_you_want_to_exit_the_app),
            destructive = true
        )
    }

    if (conversationToDelete != null) {
        val targetConv = conversationToDelete!!
        DsConfirmDialog(
            title = stringResource(R.string.chat_history_drawer_delete_conversation),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val id = targetConv.id
                conversationToDelete = null
                ai.antigem.data.preferences.PinnedChats.setPinned(id, false)
                onDeleteConversation(id)
            },
            onDismiss = { conversationToDelete = null },
            message = stringResource(
                R.string.chat_history_drawer_are_you_sure_you_want_to_delete,
                (targetConv.title.ifBlank { stringResource(R.string.main_ui_this_conversation) }).toString()
            ),
            destructive = true
        )
    }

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
    val drawerBackProgress = rememberAppPredictiveBackProgress(
        enabled = isOpen && !searchActive && !teamsOnly && workspaceHistory == null,
        holdOffscreenAfterCommit = true
    ) { previewed ->
        scope.launch {
            if (previewed) drawerState.snapTo(DrawerValue.Closed) else drawerState.close()
        }
    }

    val colors = MaterialTheme.colorScheme
    val canvas = dsGroupedCanvasColor()
    val card = dsGroupedCardColor()
    ModalDrawerSheet(
        modifier = modifier.fillMaxWidth().appPredictiveBackForeground(drawerBackProgress),
        drawerShape = RectangleShape,
        drawerContainerColor = canvas,
        drawerContentColor = colors.onBackground,
        drawerTonalElevation = 0.dp,
        windowInsets = DrawerDefaults.windowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
    ) {
        MaterialTheme(colorScheme = colors) {
        DsMaterialHost {
        Box(Modifier.fillMaxSize().imePadding()) {
            val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val topEdgeHeight = statusBarTop + 18.dp
            val topSolidFraction = if (statusBarTop > 0.dp) {
                (statusBarTop / topEdgeHeight).coerceIn(0.4f, 0.85f)
            } else 0f
            val bottomFadeHeight = 144.dp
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
                filtered.isEmpty() -> "empty"
                else -> "content"
            }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(top = statusBarTop, bottom = bottomFadeHeight),
                modifier = Modifier.fillMaxSize().dsMaterialSource(isOpen).padding(horizontal = 16.dp)
            ) {
                item("history-intro") {
                    val reducedMotion = AgclioDesign.reducedMotion
                    Column(Modifier.padding(top = 12.dp)) {
                        AnimatedContent(
                            targetState = searchActive && isOpen,
                            transitionSpec = {
                                AppMotion.Transitions.searchBarSwitch(
                                    toSearch = targetState,
                                    reducedMotion = reducedMotion
                                ) using SizeTransform(clip = false)
                            },
                            contentAlignment = Alignment.Center,
                            label = "drawer_search_bar_switch"
                        ) { showSearch ->
                            if (showSearch) {
                                Column(Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 46.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        HistorySearch(
                                            searchQuery,
                                            onQueryChange = {
                                                searchQuery = it
                                                onSearchQueryChange(it)
                                            },
                                            hint = stringResource(R.string.browser_screen_search),
                                            modifier = Modifier.weight(1f).focusRequester(searchFocusRequester)
                                                .onFocusChanged { searchFocused = it.hasFocus },
                                            onSearch = {
                                                focusManager.clearFocus(force = true)
                                                keyboard?.hide()
                                                searchActive = false
                                                if (!teamsOnly) advancedQuery = searchQuery
                                            }
                                        )
                                        DsCircleIconButton(
                                            icon = DsRoundedIcons.Close,
                                            contentDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                                            containerColor = card,
                                            separatedSurface = true,
                                            contentColor = colors.onSurface,
                                            onClick = {
                                                focusManager.clearFocus(force = true)
                                                keyboard?.hide()
                                                searchQuery = ""
                                                onSearchQueryChange("")
                                                searchActive = false
                                            }
                                        )
                                    }
                                    LaunchedEffect(Unit) {
                                        searchFocusRequester.requestFocus()
                                        keyboard?.show()
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 46.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    DsCircleIconButton(
                                        icon = DsRoundedIcons.Account,
                                        contentDescription = stringResource(R.string.accounts_ui_accounts),
                                        containerColor = card,
                                        separatedSurface = true,
                                        contentColor = colors.onSurface,
                                        onClick = onAccounts
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.app_name), Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                                    DsCircleIconButton(
                                        icon = DsRoundedIcons.Search,
                                        contentDescription = stringResource(R.string.browser_screen_search),
                                        containerColor = card,
                                        separatedSurface = true,
                                        contentColor = if (searchQuery.isNotBlank()) colors.primary else colors.onSurface,
                                        onClick = { if (isOpen) searchActive = true }
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    DsCircleIconButton(
                                        icon = DsRoundedIcons.SidebarCollapsed,
                                        contentDescription = stringResource(R.string.chat_history_drawer_back_to_conversation),
                                        containerColor = card,
                                        separatedSurface = true,
                                        contentColor = colors.onSurface,
                                        onClick = onClose
                                    )
                                }
                            }
                        }

                        Column(
                            Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            val shortcutCount = 2 + (if (paseoEnabled) 1 else 0) + (if (onFiles != null) 1 else 0) + (if (onOpenUnifiedHistory != null) 1 else 0)
                            var shortcutIndex = 0
                            DrawerShortcut(DsRoundedIcons.FolderOpen, stringResource(R.string.agy_cloud_ui_projects),
                                shortcutIndex++, shortcutCount, onClick = {
                                    focusManager.clearFocus(force = true)
                                    keyboard?.hide()
                                    searchActive = false
                                    onProjects()
                                })
                            if (paseoEnabled) {
                                DrawerShortcut(DsRoundedIcons.Branch, stringResource(R.string.chat_history_drawer_team),
                                    shortcutIndex++, shortcutCount, selected = teamsOnly, onClick = {
                                        agentFilter = null
                                        teamsOnly = !teamsOnly
                                        selectedTeamId = null
                                        if (teamsOnly) onRefreshTeams()
                                        if (showArchived) onToggleShowArchived(false)
                                    })
                            }
                            DrawerShortcut(DsRoundedIcons.Terminal, stringResource(R.string.settings_section_terminal_title),
                                shortcutIndex++, shortcutCount, onClick = onTerminal)
                            onFiles?.let { DrawerShortcut(DsRoundedIcons.Folder, stringResource(R.string.chat_history_drawer_files),
                                shortcutIndex++, shortcutCount, onClick = it) }
                            onOpenUnifiedHistory?.let { DrawerShortcut(DsRoundedIcons.History, stringResource(R.string.thread_history_title),
                                shortcutIndex++, shortcutCount, onClick = it) }
                        }
                    }
                }
                stickyHeader(key = "history-filters") {
                    Column(
                        Modifier.fillMaxWidth().background(canvas).padding(top = 2.dp, bottom = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (teamsOnly) {
                                DsIconButton(DsRoundedIcons.Back, stringResource(android.R.string.cancel), onClick = {
                                    if (selectedTeamId != null) selectedTeamId = null else teamsOnly = false
                                })
                            }
                            if (workspaceHistory != null && !teamsOnly) {
                                DsIconButton(DsRoundedIcons.Back, stringResource(R.string.chat_history_drawer_back_to_workspaces), onClick = {
                                    workspaceHistory = null
                                })
                            }
                            Text(
                                if (teamsOnly) selectedTeam?.root?.title ?: stringResource(R.string.chat_history_drawer_team)
                                else workspaceHistory?.second ?: stringResource(
                                    if (showArchived) R.string.chat_history_drawer_archived_title else R.string.chat_history_drawer_history_title
                                ),
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!teamsOnly && !searching && !groupByWorkspace && expandedParentIds.isNotEmpty()) {
                                DsIconButton(DsRoundedIcons.Up, stringResource(R.string.chat_history_drawer_collapse_all), onClick = {
                                    expandedParentIds = emptySet()
                                })
                            }
                            if (!teamsOnly) {
                                DsButton(
                                    text = stringResource(if (showArchived) R.string.chat_history_drawer_back_to_chats else R.string.chat_history_drawer_archive_short),
                                    leadingIcon = if (showArchived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                                    kind = DsButtonKind.TEXT,
                                    minHeight = AgclioDesign.sizes.touchTarget,
                                    contentColor = colors.onSurfaceVariant,
                                    onClick = {
                                        workspaceHistory = null
                                        workspaceListPosition = null
                                        teamsOnly = false
                                        onToggleShowArchived(!showArchived)
                                    }
                                )
                            }
                        }
                        if (!teamsOnly) {
                        val allAgentsLabel = stringResource(R.string.settings_all_agents)
                        val filterAgents = remember(visibleAgents) { listOf(null) + visibleAgents }
                        val filterOptions = remember(filterAgents, allAgentsLabel) {
                            filterAgents.mapIndexed { index, agent ->
                                val label = agent?.label() ?: allAgentsLabel
                                ai.antigem.ui.designsystem.DsSegmentOption(
                                    value = index, label = label, contentDescription = label
                                )
                            }
                        }
                        val selectedFilterIndex = if (teamsOnly) -1
                            else filterAgents.indexOfFirst { it == agentFilter }
                        ai.antigem.ui.designsystem.DsSlidingSelector(
                            options = filterOptions,
                            selected = selectedFilterIndex,
                            onSelect = { index ->
                                val agent = filterAgents.getOrNull(index)
                                teamsOnly = false
                                agentFilter = agent
                            },
                            modifier = Modifier.fillMaxWidth(),
                            style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                            equalWidth = true,
                            size = DsSlidingSelectorSize.Compact,
                            itemContentPadding = PaddingValues(horizontal = 2.dp, vertical = DsSlidingSelectorSize.Compact.verticalPadding)
                        ) { option, _, contentColor ->
                            val agent = filterAgents.getOrNull(option.value)
                            if (agent == null) {
                                Icon(DsRoundedIcons.Runtime, null, Modifier.size(20.dp), tint = contentColor)
                            } else {
                                AgentBrandLogo(
                                    agent = agent,
                                    size = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                    tone = BrandLogoTone.BrandColor,
                                    tint = contentColor
                                )
                            }
                        }
                        }
                        if (!teamsOnly && groupByWorkspace && (grouped.isNotEmpty() || workspaceHistory != null)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = AgclioDesign.spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val detail = workspaceHistory
                                Text(
                                    text = if (detail == null) stringResource(R.string.chat_history_drawer_workspaces)
                                    else stringResource(R.string.chat_history_drawer_conversation_count, grouped[detail.first]?.size ?: 0),
                                    style = AgclioDesign.typography.sectionTitle,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                if (detail == null && !searching) {
                                    val anyOpen = grouped.keys.any { it in openGroups }
                                    DsButton(
                                        text = stringResource(if (anyOpen) R.string.chat_history_drawer_collapse_workspaces else R.string.chat_history_drawer_expand_all),
                                        leadingIcon = if (anyOpen) DsRoundedIcons.Up else DsRoundedIcons.Down,
                                        kind = DsButtonKind.TEXT,
                                        minHeight = AgclioDesign.sizes.touchTarget,
                                        contentColor = colors.onSurfaceVariant,
                                        onClick = {
                                            manualOpenGroups = if (anyOpen) emptySet() else grouped.keys.toSet()
                                            if (anyOpen) expandedParentIds = emptySet()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                if (teamsOnly) {
                    if (!paseoConnected || !paseoDirectoryReady) {
                        item("team-connection") {
                            val failed = !paseoError.isNullOrBlank()
                            if (!failed && !paseoDirectoryReady && paseoConnected) {
                                SidebarChatListSkeleton()
                            } else {
                                DsEmptyState(
                                    icon = DsRoundedIcons.Branch,
                                    title = stringResource(if (failed) R.string.agclio_team_sync_failed else R.string.agclio_team_connect),
                                    subtitle = paseoError ?: stringResource(R.string.agclio_team_connect_hint),
                                    actionLabel = stringResource(R.string.agclio_team_open_settings),
                                    onAction = onOpenPaseoSettings
                                )
                            }
                        }
                    } else if (selectedTeam != null) {
                        item("team-summary") {
                            Text(
                                stringResource(R.string.agclio_team_member_count, selectedTeam.members.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                        items(selectedTeam.members, key = { "team-member:${it.conversation.id}" }) { member ->
                            val agent = member.conversation
                            DsActionItem(
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(agent.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        val status = stringResource(if (agent.isRunning) R.string.agclio_team_running else R.string.agclio_team_idle)
                                        Text(listOfNotNull(
                                            stringResource(if (member.depth == 0) R.string.agclio_team_root else R.string.agclio_team_member),
                                            agent.paseoProvider?.takeIf { it.isNotBlank() },
                                            agent.modelId.takeIf { it.isNotBlank() },
                                            status
                                        ).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                    }
                                },
                                leadingIcon = { Icon(DsRoundedIcons.Branch, null, Modifier.size(20.dp)) },
                                trailingIcon = { Icon(DsRoundedIcons.Right, null) },
                                onClick = { onSelectConversation(agent.id) }
                            )
                        }
                    } else {
                        val visibleTeams = teams.filter { team ->
                            searchQuery.isBlank() || team.members.any { it.conversation.title.contains(searchQuery, ignoreCase = true) }
                        }
                        if (visibleTeams.isEmpty()) {
                            item("team-empty") {
                                DsEmptyState(
                                    icon = DsRoundedIcons.Branch,
                                    title = stringResource(if (teams.isEmpty()) R.string.agclio_team_empty else R.string.agclio_team_no_match),
                                    subtitle = if (teams.isEmpty()) stringResource(R.string.agclio_team_empty_hint) else null,
                                    actionLabel = if (teams.isEmpty()) stringResource(R.string.agclio_team_new_chat) else null,
                                    onAction = if (teams.isEmpty()) onNewTeamChat else null
                                )
                            }
                        }
                        items(visibleTeams, key = { "team-root:${it.root.id}" }) { team ->
                            DsActionItem(
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(team.root.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        val count = stringResource(R.string.agclio_team_member_count, team.members.size)
                                        val status = stringResource(if (team.members.any { it.conversation.isRunning }) R.string.agclio_team_running else R.string.agclio_team_idle)
                                        Text("$count · $status", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                    }
                                },
                                leadingIcon = { Icon(DsRoundedIcons.Branch, null, Modifier.size(22.dp)) },
                                trailingIcon = { Icon(DsRoundedIcons.Right, null) },
                                onClick = { selectedTeamId = team.root.id }
                            )
                        }
                    }
                } else if (state != "content") {
                    item("history-state") {
                        when (state) {
                            "engine_warming" -> {
                                DrawerEngineWarmingUpView()
                            }

                            "loading" -> {
                                SidebarChatListSkeleton()
                            }

                            "empty" -> {
                                DsEmptyState(
                                    icon = DsIconKind.Chat.vector,
                                    title = if (searchQuery.isNotBlank()) stringResource(R.string.chat_history_drawer_no_chats_found_matching, (if (showArchived) "archived " else "").toString(), searchQuery.toString())
                                        else if (showArchived) stringResource(R.string.chat_history_drawer_no_archived_chats_archive_a_chat_from)
                                        else stringResource(R.string.chat_history_drawer_no_recent_chats)
                                )
                            }
                            else -> Unit
                        }
                    }
                } else {
                    if (workspaceHistory != null && groupByWorkspace) {
                        val detailChats = grouped[workspaceHistory!!.first].orEmpty()
                        if (detailChats.isEmpty()) {
                            item("workspace-history-empty") {
                                DsEmptyState(
                                    icon = DsIconKind.Chat.vector,
                                    title = stringResource(R.string.chat_history_drawer_no_recent_chats)
                                )
                            }
                        } else {
                            val detailTree = buildVisibleChatTree(detailChats, subagentsByParent, visibleExpandedParents)
                            items(detailTree, key = { it.conv.id }) { item -> historyRow(item) }
                        }
                    } else if (!groupByWorkspace) {
                        val visibleTree =
                            buildVisibleChatTree(topLevelChats, subagentsByParent, visibleExpandedParents)
                        val firstPinnedId = visibleTree.firstOrNull {
                            it.depth == 0 && it.conv.id in pinnedIds
                        }?.conv?.id
                        items(visibleTree, key = { it.conv.id }) { item ->
                            if (item.conv.id == firstPinnedId) {
                                Text(
                                    stringResource(R.string.upgrade_201_chat_pinned), modifier = Modifier.padding(start = 10.dp, top = 9.dp, bottom = 3.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            historyRow(item)
                        }
                    } else {
                        grouped.forEach { (groupName, chats) ->
                            val isOpenGroup = searching || groupName in openGroups
                            val displayChats = historyPreviewChats(chats, selectedRootId, searching)
                            val hasMore = !searching && displayChats.size < chats.size
                            val label = groupLabels.getValue(groupName)
                            val description = historyWorkspaceDescription(groupName, chats.first())
                            val disambiguation = if (label in duplicateLabels) {
                                if (description.length > 28) description.take(13) + "…" + description.takeLast(13)
                                else description
                            } else null

                            item(key = "hdr_$groupName") {
                                val name = when (groupName) {
                                    PINNED_GROUP -> stringResource(R.string.upgrade_201_chat_pinned)
                                    NO_WORKSPACE_GROUP -> stringResource(R.string.chat_history_drawer_no_workspace)
                                    else -> label
                                }
                                val localWorkspacePath = if (groupName.startsWith("path:")) {
                                    groupName.removePrefix("path:").takeIf { it.isNotBlank() }
                                } else null
                                val canSwipe = localWorkspacePath != null && onOpenProjectInstructions != null && !searching
                                val density = LocalDensity.current
                                val revealWidthPx = with(density) { 128.dp.toPx() }
                                var dragOffsetPx by remember(groupName) { mutableFloatStateOf(0f) }
                                var isDragging by remember(groupName) { mutableStateOf(false) }
                                val targetOffsetPx = when {
                                    isDragging -> dragOffsetPx
                                    swipedWorkspaceKey == groupName -> -revealWidthPx
                                    else -> 0f
                                }
                                val animatedOffsetPx by animateFloatAsState(
                                    targetValue = targetOffsetPx,
                                    animationSpec = AppMotion.Springs.gentle(AgclioDesign.reducedMotion),
                                    label = "ws_swipe_offset"
                                )
                                Box(
                                    modifier = dsObjectItemMotion()
                                        .fillMaxWidth()
                                        .padding(top = AgclioDesign.spacing.listItemGap)
                                        .clip(RoundedCornerShape(
                                            topStart = AgclioDesign.radii.cardGroup,
                                            topEnd = AgclioDesign.radii.cardGroup,
                                            bottomStart = if (isOpenGroup) 0.dp else AgclioDesign.radii.cardGroup,
                                            bottomEnd = if (isOpenGroup) 0.dp else AgclioDesign.radii.cardGroup
                                        ))
                                        .background(card)
                                ) {
                                    if (canSwipe && animatedOffsetPx < -2f) {
                                        Row(
                                            modifier = Modifier
                                                .matchParentSize()
                                                .padding(1.dp)
                                                .clip(RoundedCornerShape(13.dp))
                                                .background(card),
                                            horizontalArrangement = Arrangement.End,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .width(62.dp)
                                                    .fillMaxHeight()
                                                    .background(colors.surfaceVariant)
                                                    .clickable {
                                                        swipedWorkspaceKey = null
                                                        workspaceClipboard.setText(AnnotatedString(description))
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    DsRoundedIcons.Copy,
                                                    contentDescription = copyPathLabel,
                                                    tint = colors.onSurfaceVariant,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .width(64.dp)
                                                    .fillMaxHeight()
                                                    .background(dsHighContrastFill())
                                                    .clickable {
                                                        swipedWorkspaceKey = null
                                                        onOpenProjectInstructions?.invoke(localWorkspacePath!!)
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    DsRoundedIcons.Context,
                                                    contentDescription = projectInstructionsLabel,
                                                    tint = dsOnHighContrastFill(),
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .offset { IntOffset(animatedOffsetPx.roundToInt(), 0) }
                                            .background(card)
                                            .then(
                                                if (canSwipe) {
                                                    Modifier.pointerInput(groupName, revealWidthPx) {
                                                        detectHorizontalDragGestures(
                                                            onDragStart = {
                                                                isDragging = true
                                                                dragOffsetPx = if (swipedWorkspaceKey == groupName) -revealWidthPx else 0f
                                                            },
                                                            onHorizontalDrag = { _, dragAmount ->
                                                                dragOffsetPx = (dragOffsetPx + dragAmount).coerceIn(-revealWidthPx * 1.1f, 0f)
                                                            },
                                                            onDragEnd = {
                                                                isDragging = false
                                                                swipedWorkspaceKey = if (dragOffsetPx < -revealWidthPx * 0.42f) groupName else null
                                                                dragOffsetPx = 0f
                                                            },
                                                            onDragCancel = {
                                                                isDragging = false
                                                                dragOffsetPx = 0f
                                                            }
                                                        )
                                                    }
                                                } else Modifier
                                            )
                                            .combinedClickable(
                                                enabled = !searching,
                                                onClick = {
                                                    if (swipedWorkspaceKey != null) {
                                                        swipedWorkspaceKey = null
                                                    } else {
                                                        manualOpenGroups = if (isOpenGroup) openGroups - groupName
                                                            else openGroups + groupName
                                                    }
                                                },
                                                onLongClick = if (groupName != PINNED_GROUP && groupName != NO_WORKSPACE_GROUP) {
                                                    {
                                                        swipedWorkspaceKey = null
                                                        workspaceDetails = Triple(name, description, localWorkspacePath)
                                                    }
                                                } else null
                                            )
                                            .heightIn(min = AgclioDesign.sizes.listRow)
                                            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                                    ) {
                                        Icon(
                                            imageVector = when (groupName) {
                                                PINNED_GROUP -> DsRoundedIcons.Pin
                                                NO_WORKSPACE_GROUP -> DsRoundedIcons.FolderOff
                                                else -> if (isOpenGroup) DsRoundedIcons.FolderOpen else DsRoundedIcons.Folder
                                            },
                                            contentDescription = null,
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(AgclioDesign.iconSizes.lg)
                                        )
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            Text(
                                                name,
                                                style = AgclioDesign.typography.rowTitle,
                                                fontWeight = FontWeight.Medium,
                                                color = colors.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                stringResource(R.string.chat_history_drawer_conversation_count, chats.size),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant
                                            )
                                            if (disambiguation != null) {
                                                Text(
                                                    disambiguation,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        val rotation by AppMotion.disclosureRotation(isOpenGroup)
                                        Icon(
                                            DsRoundedIcons.Right,
                                            stringResource(if (isOpenGroup) R.string.chat_history_drawer_collapse_group else R.string.chat_history_drawer_expand_group),
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                                                .rotate(if (LocalLayoutDirection.current == LayoutDirection.Rtl) -rotation else rotation)
                                        )
                                    }
                                    if (isOpenGroup) {
                                        DsHairlineDivider(Modifier.align(Alignment.BottomCenter)
                                            .padding(horizontal = AgclioDesign.spacing.md))
                                    }
                                }
                            }

                            if (!isOpenGroup) return@forEach

                            val groupTree =
                                buildVisibleChatTree(displayChats, subagentsByParent, visibleExpandedParents)
                            items(groupTree, key = { it.conv.id }) { item ->
                                val last = !hasMore && item.conv.id == groupTree.lastOrNull()?.conv?.id
                                Box(
                                    dsObjectItemMotion().fillMaxWidth()
                                        .then(if (last) Modifier.clip(RoundedCornerShape(
                                            bottomStart = AgclioDesign.radii.cardGroup,
                                            bottomEnd = AgclioDesign.radii.cardGroup
                                        )) else Modifier)
                                        .background(card)
                                        .padding(horizontal = AgclioDesign.spacing.sm)
                                        .padding(top = AgclioDesign.spacing.xxs)
                                        .padding(bottom = if (last) AgclioDesign.spacing.sm else 0.dp)
                                ) {
                                    historyRow(item)
                                }
                            }
                            if (hasMore) {
                                item(key = "more_$groupName") {
                                    val name = when (groupName) {
                                        PINNED_GROUP -> stringResource(R.string.upgrade_201_chat_pinned)
                                        NO_WORKSPACE_GROUP -> stringResource(R.string.chat_history_drawer_no_workspace)
                                        else -> label
                                    }
                                    Row(
                                        modifier = dsObjectItemMotion().fillMaxWidth()
                                            .clip(RoundedCornerShape(
                                                bottomStart = AgclioDesign.radii.cardGroup,
                                                bottomEnd = AgclioDesign.radii.cardGroup
                                            ))
                                            .background(card)
                                            .clickable {
                                                workspaceListPosition = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                                workspaceHistory = groupName to name
                                            }
                                            .heightIn(min = AgclioDesign.sizes.touchTarget)
                                            .padding(horizontal = AgclioDesign.spacing.md),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            stringResource(R.string.chat_history_drawer_view_all, chats.size),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.onSurfaceVariant,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Icon(
                                            DsRoundedIcons.Forward, null,
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // Top & bottom edge materials share the unified DsMaterial settings-driven blur/fade.
            Box(
                Modifier.align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(topEdgeHeight)
                    .dsEdgeMaterial(
                        base = canvas,
                        edge = DsEdge.Top,
                        backdrop = isOpen,
                        solidFraction = topSolidFraction
                    )
            )
            Box(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(bottomFadeHeight)
                    .dsEdgeMaterial(
                        base = canvas,
                        edge = DsEdge.Bottom,
                        backdrop = isOpen,
                        solidFraction = 0.28f
                    )
            )
            DsCircleIconButton(
                icon = DsRoundedIcons.Settings,
                contentDescription = stringResource(R.string.chat_history_drawer_settings),
                containerColor = card,
                separatedSurface = true,
                contentColor = colors.onSurface,
                onClick = onOpenSettings,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 10.dp)
            )
            val newChatInteraction = remember { MutableInteractionSource() }
            Surface(
                onClick = onNewChat,
                interactionSource = newChatInteraction,
                shape = CircleShape,
                color = dsHighContrastFill(),
                contentColor = dsOnHighContrastFill(),
                modifier = Modifier.align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 10.dp)
                    .pressScaleFeedback(newChatInteraction)
                    .height(AgclioDesign.sizes.topBarCircleButton)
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
                    onSelectConversation = onSelectConversation,
                    onDismiss = { advancedQuery = null }
                )
            }
        }
        }
    }
    }
}

@Composable
private fun HistorySearch(
    query: String,
    onQueryChange: (String) -> Unit,
    hint: String,
    modifier: Modifier,
    onSearch: () -> Unit
) {
    DsPillSearchField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = hint,
        clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
        modifier = modifier,
        onSearch = onSearch
    )
}

@Composable
private fun DrawerShortcut(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    index: Int,
    count: Int,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(ai.antigem.ui.designsystem.dsGroupedRowShape(index, count, 22.dp, 3.dp))
            .background(if (selected) dsSoftSelectedFill() else dsGroupedCardColor())
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(label, style = AgclioDesign.typography.rowTitle)
    }
}

@Composable
private fun historyDate(timestamp: Long): String {
    val context = LocalContext.current
    val date = Date(timestamp)
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    val day = Calendar.getInstance().apply { timeInMillis = timestamp }
    return when {
        android.text.format.DateUtils.isToday(timestamp) ->
            android.text.format.DateFormat.getTimeFormat(context).format(date)
        day.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
            day.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR) ->
            android.text.format.DateUtils.getRelativeTimeSpanString(
                timestamp, System.currentTimeMillis(), android.text.format.DateUtils.DAY_IN_MILLIS
            ).toString()
        else -> android.text.format.DateUtils.formatDateTime(
            context, timestamp, android.text.format.DateUtils.FORMAT_SHOW_DATE
        )
    }
}

@Composable
private fun formatRelativeTime(timestampMillis: Long): String {
    if (timestampMillis <= 0L) return ""
    val now = System.currentTimeMillis()
    val diff = (now - timestampMillis).coerceAtLeast(0L)
    val minutes = diff / 60_000L
    val hours = diff / 3_600_000L
    val days = diff / 86_400_000L
    val months = days / 30L
    val years = days / 365L

    return when {
        minutes < 1 -> stringResource(R.string.main_ui_now)
        hours < 1 -> stringResource(R.string.main_ui_m, minutes)
        days < 1 -> stringResource(R.string.main_ui_h, hours)
        days < 30 -> stringResource(R.string.main_ui_d, days)
        days < 365 -> stringResource(R.string.main_ui_mo, months.coerceAtLeast(1))
        else -> stringResource(R.string.main_ui_y, years.coerceAtLeast(1))
    }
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
private fun ChatHistoryItemRow(
    conv: Conversation,
    isSelected: Boolean,
    activeInst: ai.antigem.data.remote.AgyActiveInstance?,
    isActivelyRunning: Boolean,
    isScheduledOrBackground: Boolean,
    depth: Int = 0,
    displayName: String = conv.title,
    showAgentLogo: Boolean = true,
    subagents: List<Conversation> = emptyList(),
    isSubagentsExpanded: Boolean = false,
    onToggleSubagents: (() -> Unit)? = null,
    onSelectConversation: (String) -> Unit,
    onForkConversation: (String) -> Unit,
    onHandoffConversation: (Conversation) -> Unit = {},
    canFork: Boolean,
    onRequestDelete: (Conversation) -> Unit,
    onTerminateInstance: (ai.antigem.data.remote.AgyActiveInstance, String) -> Unit,
    /** Pinned to the top of the list: a small pin shows next to the time. */
    isPinned: Boolean = false,
    /** Pins / unpins from the ⋮ menu; null (sub-agent rows) hides the item. */
    onTogglePin: (() -> Unit)? = null,
    claudeActions: ClaudeDrawerActions? = null
) {
    var menuExpanded by remember(conv.id) { mutableStateOf(false) }
    var pendingMenuAction by remember(conv.id) { mutableStateOf<(() -> Unit)?>(null) }
    val isSubagent = depth > 0
    val guideLevels = depth.coerceAtMost(4)
    val startPadding = (guideLevels * 12).dp
    val guideColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f)
    val statusDotColor = when {
        isActivelyRunning -> MaterialTheme.colorScheme.onSurface
        isScheduledOrBackground -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                repeat(guideLevels) { level ->
                    val offset = (6 + level * 12).dp.toPx()
                    val x = if (layoutDirection == LayoutDirection.Ltr) offset else size.width - offset
                    drawLine(guideColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                }
            }
            .padding(start = startPadding)
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(
                if (isSelected || menuExpanded) dsSoftSelectedFill()
                else Color.Transparent
            )
            .combinedClickable(
                onClick = { onSelectConversation(conv.id) },
                onLongClickLabel = if (conv.readOnly) null else stringResource(R.string.chat_history_drawer_options),
                onLongClick = if (conv.readOnly) null else {
                    { if (pendingMenuAction == null) menuExpanded = true }
                }
            )
            .heightIn(min = AgclioDesign.sizes.touchTarget)
            .padding(horizontal = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Chevron and title have independent actions; leaf rows need no chevron slot.
        if (subagents.isNotEmpty() && onToggleSubagents != null) {
            Box(
                Modifier.size(width = 30.dp, height = 44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onToggleSubagents),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (isSubagentsExpanded) DsRoundedIcons.Down else DsRoundedIcons.Right,
                    stringResource(if (isSubagentsExpanded) R.string.chat_history_drawer_collapse_subagents
                        else R.string.chat_history_drawer_expand_subagents),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp)
                )
            }
        }

        if (isSubagent) {
            Icon(DsRoundedIcons.Branch, stringResource(R.string.chat_history_drawer_subagent),
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
        } else if (conv.isCloud || showAgentLogo) {
            if (conv.isCloud) {
                Icon(DsRoundedIcons.Cloud, stringResource(R.string.chat_history_drawer_cloud_chat),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
            } else {
                val customAcpId = conv.acpProvider?.takeIf {
                    it.isNotBlank() && it !in setOf("agy", "codex", "claude", "opencode")
                }
                if (customAcpId != null) {
                    val acpContext = LocalContext.current
                    val acpProviders by remember(acpContext) {
                        ai.antigem.data.agent.acp.AcpPreferences.get(acpContext).providers
                    }.collectAsState()
                    val matchedAcp = remember(acpProviders, customAcpId) {
                        acpProviders.firstOrNull { it.id == customAcpId }
                    }
                    val acpLabel = conv.acpProviderName?.takeIf { it.isNotBlank() }
                        ?: matchedAcp?.name
                        ?: "ACP"
                    Box(Modifier.semantics { contentDescription = acpLabel }) {
                        AcpAgentIcon(
                            registryId = matchedAcp?.registryId ?: customAcpId,
                            name = acpLabel,
                            iconUrl = matchedAcp?.iconUrl,
                            containerSize = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                            iconSize = 13.dp,
                        )
                    }
                } else if (conv.paseo && ai.antigem.data.agent.paseo.paseoAgentKind(conv.paseoProvider) == null) {
                    Box(Modifier.semantics { contentDescription = "Paseo" }) {
                        BrandLogo(BrandMarks.PASEO, size = ai.antigem.ui.components.BrandLogoSizes.Capsule, tone = BrandLogoTone.BrandColor)
                    }
                } else {
                    val displayAgent = if (conv.paseo) ai.antigem.data.agent.paseo.paseoAgentKind(conv.paseoProvider) ?: conv.agent else conv.agent
                    Box(Modifier.semantics { contentDescription = displayAgent.label() }) {
                        AgentBrandLogo(displayAgent, size = ai.antigem.ui.components.BrandLogoSizes.Capsule, tone = BrandLogoTone.BrandColor)
                    }
                }
            }
            Spacer(Modifier.width(6.dp))
        }

        Text(
            text = displayName,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = when {
                isSelected -> FontWeight.SemiBold
                conv.hasUnread || conv.awaitingApproval -> FontWeight.Medium
                else -> FontWeight.Normal
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        if (conv.awaitingApproval) {
            Spacer(Modifier.width(6.dp))
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = AppColors.warning.copy(alpha = 0.16f)
            ) {
                Text(
                    text = "待确认",
                    style = MaterialTheme.typography.labelSmall,
                    color = AppColors.warning,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    maxLines = 1
                )
            }
        } else if (conv.hasUnread && !isSelected) {
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
            )
        }

        if (isPinned) {
            Spacer(Modifier.width(4.dp))
            Icon(DsRoundedIcons.Pin, stringResource(R.string.upgrade_201_chat_pinned),
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(12.dp))
        }
        if (subagents.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Text(subagents.size.toString(), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (conv.updatedAt > 0L) {
            Spacer(Modifier.width(6.dp))
            Text(historyDate(conv.updatedAt), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }

        Spacer(modifier = Modifier.width(4.dp))

        if (activeInst != null) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable {
                        onTerminateInstance(activeInst, conv.title)
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(MaterialTheme.colorScheme.onSurface, CircleShape)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "运行中",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
        } else if (statusDotColor != null) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 2.dp)
                    .size(7.dp)
                    .background(statusDotColor, CircleShape)
            )
            Spacer(modifier = Modifier.width(4.dp))
        }

        var showRename by remember { mutableStateOf(false) }
        val isClaudeConv = conv.agent == ai.antigem.domain.model.AgentKind.CLAUDE
        // Claude Code and OpenCode chats: renamed, exported and shared through claudeActions (routed by agent)
        val isAgentConv = conv.agent != ai.antigem.domain.model.AgentKind.AGY
        val clipboardManager = LocalClipboardManager.current
        val context = LocalContext.current

        val scope = rememberCoroutineScope()
        val snackbarHostState = ai.antigem.ui.components.LocalSnackbarHostState.current
        var nativeExport by remember(conv.id) { mutableStateOf<Boolean?>(null) }
        var nativeExportBusy by remember(conv.id) { mutableStateOf(false) }
        nativeExport?.let { sanitize ->
            DsConfirmDialog(
                title = if (sanitize) "导出脱敏 OpenCode JSON" else "备份原始 OpenCode JSON",
                message = if (sanitize) "由 OpenCode 脱敏原生会话内容，原始文本不可通过导入恢复。"
                    else "原始 JSON 可能包含聊天内容、文件数据和敏感路径。它是原生会话记录，不是工作区文件或快照备份。",
                confirmLabel = "导出", dismissLabel = "取消",
                confirmEnabled = !nativeExportBusy,
                onDismiss = { nativeExport = null },
                onConfirm = {
                    nativeExport = null
                    if (!nativeExportBusy) {
                        nativeExportBusy = true
                        scope.launch {
                            try {
                                val loader = claudeActions?.exportOpenCode ?: error("原生导出不可用。")
                                val content = loader(conv.id, sanitize).getOrThrow()
                                val name = ConversationExportHelper.saveNativeJson(context, conv.title, content, sanitize).getOrThrow()
                                AppToastHelper.showToast("已保存：$name", ChatToastType.SUCCESS)
                            } catch (failure: Exception) {
                                if (failure is kotlinx.coroutines.CancellationException) throw failure
                                AppToastHelper.showToast("原生导出失败：${failure.message}", ChatToastType.ERROR)
                            } finally { nativeExportBusy = false }
                        }
                    }
                }
            )
        }

        if (showRename && claudeActions != null) {
            var newTitle by remember { mutableStateOf(conv.title) }
            DsConfirmDialog(
                title = stringResource(R.string.chat_history_drawer_rename_chat),
                confirmLabel = stringResource(R.string.claude_providers_page_save),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                confirmEnabled = newTitle.isNotBlank(),
                onConfirm = {
                    claudeActions.rename(conv.id, newTitle)
                    showRename = false
                },
                onDismiss = { showRename = false }
            ) {
                DsTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // a read-only chat (a Claude Code subagent) has nothing to do but open it
        if (!conv.readOnly) Box {
            // Keep a trailing anchor for the shared popup without reserving a menu button.
            Spacer(Modifier.width(1.dp).height(44.dp))

            DsAnchoredPopup(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                maxMenuWidth = 260.dp,
                fitContent = true,
                onClosed = {
                    val action = pendingMenuAction
                    pendingMenuAction = null
                    action?.invoke()
                }
            ) {
                val dismissThen: (() -> Unit) -> () -> Unit = { action ->
                    {
                        if (menuExpanded && pendingMenuAction == null) {
                            pendingMenuAction = action
                            menuExpanded = false
                        }
                    }
                }
                if (onTogglePin != null) {
                    DsActionItem(
                        text = { Text(if (isPinned) stringResource(R.string.upgrade_201_chat_unpin) else stringResource(R.string.upgrade_201_chat_pin_to_top)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Pin,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            onTogglePin()
                            AppToastHelper.showToast(context.getString(if (isPinned) R.string.upgrade_201_chat_chat_unpinned else R.string.upgrade_201_chat_chat_pinned), ChatToastType.SUCCESS)
                        }
                    )
                }
                DsActionItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_copy_conversation_id)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Copy,
                            contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                    },
                    onClick = dismissThen {
                        clipboardManager.setText(AnnotatedString(conv.id))
                        AppToastHelper.showToast(context.getString(R.string.main_ui_conversation_id_copied), ChatToastType.SUCCESS)
                    }
                )
                if (canFork) DsActionItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_fork_conversation)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Branch,
                            contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                    },
                    onClick = dismissThen {
                        onForkConversation(conv.id)
                    }
                )
                if (!isSubagent && !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) DsActionItem(
                    text = { Text("切换引擎继续") },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.History,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                    },
                    onClick = dismissThen {
                        onHandoffConversation(conv)
                    }
                )
                if (claudeActions != null) {  // every agent: AGY renames go to the daemon annotations
                    DsActionItem(
                        text = { Text(if (conv.acpProvider != null) "修改本地标题" else stringResource(R.string.agy_cloud_ui_rename)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Edit,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            showRename = true
                        }
                    )
                }
                if (conv.agent == ai.antigem.domain.model.AgentKind.DSH &&
                    !conv.hasUnread && !isSelected && claudeActions?.markUnread != null
                ) {
                    DsActionItem(
                        text = { Text("标为未读") },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Notifications,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            claudeActions.markUnread.invoke(conv.id)
                        }
                    )
                }
                if (isClaudeConv && claudeActions != null) {
                    DsActionItem(
                        text = { Text(stringResource(R.string.chat_history_drawer_restart_chat)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            claudeActions.restart(conv.id) { msg ->
                                scope.launch { AppToastHelper.showToast(msg, longDuration = true) }
                            }
                        }
                    )
                }
                ai.antigem.ui.designsystem.DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
                for (format in listOf(ConversationExportHelper.ExportFormat.MARKDOWN, ConversationExportHelper.ExportFormat.HTML)) {
                    val markdown = format == ConversationExportHelper.ExportFormat.MARKDOWN
                    DsActionItem(
                        text = { Text(stringResource(if (markdown) R.string.chat_history_drawer_export_markdown_md else R.string.chat_history_drawer_export_standalone_html)) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (markdown) DsRoundedIcons.File else DsRoundedIcons.Code,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            AppToastHelper.showToast(
                                context.getString(if (markdown) R.string.main_ui_exporting_markdown else R.string.main_ui_exporting_html),
                                ChatToastType.INFO
                            )
                            scope.launch(Dispatchers.IO) {
                                ConversationExportHelper.exportConversation(
                                    context = context,
                                    conversationId = conv.id,
                                    title = conv.title,
                                    activeMessages = if (isAgentConv) claudeActions?.loadMessages?.invoke(conv.id) else null,
                                    allowAgyFallback = !isAgentConv,
                                    format = format,
                                    snackbarHostState = snackbarHostState
                                )
                            }
                        }
                    )
                }
                val nativeOpenCode = conv.agent == ai.antigem.domain.model.AgentKind.OPENCODE &&
                    conv.acpProvider == null && !conv.paseo
                if (nativeOpenCode && claudeActions?.exportOpenCode != null && !nativeExportBusy) {
                    DsActionItem(text = { Text("导出脱敏 JSON") }, onClick = dismissThen { nativeExport = true })
                    DsActionItem(text = { Text("备份原始 JSON") }, onClick = dismissThen { nativeExport = false })
                }
                if (nativeOpenCode && !isSubagent && !isSelected && !isActivelyRunning && claudeActions?.moveOpenCode != null) {
                    DsActionItem(text = { Text("移动到当前工作区") },
                        onClick = dismissThen { claudeActions.moveOpenCode?.invoke(conv.id) })
                }
                DsActionItem(
                    text = { Text(stringResource(R.string.share_text)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Share,
                            contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                    },
                    onClick = dismissThen {
                        ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_preparing_agclio_share), ai.antigem.ui.components.ChatToastType.INFO)
                        scope.launch(Dispatchers.IO) {
                            ConversationShareHelper.shareConversation(
                                context = context,
                                conversationId = conv.id,
                                title = conv.title,
                                activeMessages = if (isAgentConv) claudeActions?.loadMessages?.invoke(conv.id) else null,
                                allowAgyFallback = !isAgentConv,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    }
                )
                ai.antigem.ui.designsystem.DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
                if (claudeActions != null) {
                    DsActionItem(
                        text = { Text(if (conv.archived) stringResource(R.string.chat_history_drawer_unarchive) else stringResource(R.string.chat_history_drawer_archive)) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (conv.archived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            claudeActions.archive(conv.id, !conv.archived)
                            AppToastHelper.showToast(if (conv.archived) context.getString(R.string.main_ui_chat_unarchived) else context.getString(R.string.main_ui_chat_archived), ChatToastType.SUCCESS)
                        }
                    )
                }
                DsActionItem(
                    destructive = true,
                    text = {
                        Text(
                            stringResource(R.string.chat_history_drawer_delete_conversation_2)
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Delete,
                            contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                    },
                    onClick = dismissThen {
                        onRequestDelete(conv)
                    }
                )
            }
        }
    }
}

/** Local search filter treatment: preserve the compact history-search appearance. */
@Composable
private fun HistorySearchFilterSurface(
    selected: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Surface(
        shape = shape,
        color = if (selected) AppColors.primary.copy(alpha = 0.15f)
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, if (selected) AppColors.primary
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
        modifier = Modifier.clip(shape).clickable(onClick = onClick),
        content = content
    )
}

@Composable
fun SearchChatsDialog(
    conversations: List<Conversation>,
    currentConversationId: String?,
    onSelectConversation: (String) -> Unit,
    onDismiss: () -> Unit,
    initialQuery: String = ""
) {
    var query by remember(initialQuery) { mutableStateOf(initialQuery) }
    var selectedTimeFilter by remember { mutableStateOf("All") }
    var selectedWorkspaceFilter by remember { mutableStateOf("All") }

    val workspaces = remember(conversations) {
        val list = mutableListOf("All")
        conversations.forEach { conv ->
            if (conv.workspaceUri.isNotBlank()) {
                val clean = conv.workspaceUri.removePrefix("file://").trimEnd('/')
                val name = java.io.File(clean).name.ifBlank { "工作区" }
                if (!list.contains(name)) list.add(name)
            }
        }
        list
    }

    val results = remember(conversations, query, selectedTimeFilter, selectedWorkspaceFilter) {
        val now = System.currentTimeMillis()
        conversations.filter { conv ->
            val matchesTime = when (selectedTimeFilter) {
                "Today" -> (now - conv.updatedAt) < 24 * 3600_000L
                "Past 7d" -> (now - conv.updatedAt) < 7 * 24 * 3600_000L
                "Past 30d" -> (now - conv.updatedAt) < 30L * 24 * 3600_000L
                else -> true
            }

            val matchesWorkspace = when (selectedWorkspaceFilter) {
                "All" -> true
                else -> {
                    val clean = conv.workspaceUri.removePrefix("file://").trimEnd('/')
                    val name = java.io.File(clean).name.ifBlank { "Workspace" }
                    name.equals(selectedWorkspaceFilter, ignoreCase = true)
                }
            }

            val matchesQuery = if (query.isBlank()) true else {
                conv.title.contains(query, ignoreCase = true) ||
                        (conv.subagentRole?.contains(query, ignoreCase = true) == true) ||
                        (conv.summary?.contains(query, ignoreCase = true) == true) ||
                        conv.modelId.contains(query, ignoreCase = true)
            }

            matchesTime && matchesWorkspace && matchesQuery
        }
    }

    DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.82f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            shadowElevation = 12.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column {
                            Text(
                                text = stringResource(R.string.chat_history_drawer_search_conversations),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.chat_history_drawer_total_chats_indexed, conversations.size.toString()),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        }
                    }

                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        iconSize = 18.dp
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Search input bar
                DsSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.chat_history_drawer_search_by_title_topic_or_model),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Filter chips (Time & Workspace)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Time filters
                    listOf("All", "Today", "Past 7d", "Past 30d").forEach { timeLabel ->
                        val isSelected = selectedTimeFilter == timeLabel
                        HistorySearchFilterSurface(selected = isSelected, onClick = { selectedTimeFilter = timeLabel }) {
                            Text(
                                text = stringResource(when (timeLabel) {
                                    "Today" -> R.string.main_ui_today
                                    "Past 7d" -> R.string.main_ui_past_7d
                                    "Past 30d" -> R.string.main_ui_past_30d
                                    else -> R.string.skills_and_plugins_sub_screen_all
                                }),
                                fontSize = 11.5.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(
                                    alpha = 0.8f
                                ),
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                            )
                        }
                    }

                    if (workspaces.size > 1) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Box(
                            modifier = Modifier.size(width = 1.dp, height = 16.dp)
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f))
                        )
                        Spacer(modifier = Modifier.width(4.dp))

                        workspaces.forEach { wsName ->
                            val isSelected = selectedWorkspaceFilter == wsName
                            HistorySearchFilterSurface(selected = isSelected, onClick = { selectedWorkspaceFilter = wsName }) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (wsName != "All") {
                                        Icon(
                                            imageVector = DsRoundedIcons.Folder,
                                            contentDescription = null,
                                            tint = if (isSelected) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(
                                                alpha = 0.6f
                                            ),
                                            modifier = Modifier.size(12.dp)
                                        )
                                    }
                                    Text(
                                        text = if (wsName == "All") stringResource(R.string.skills_and_plugins_sub_screen_all) else wsName,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isSelected) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(
                                            alpha = 0.8f
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Results count
                Text(
                    text = stringResource(R.string.chat_history_drawer_match, results.size.toString(), (if (results.size != 1) "es" else "").toString()),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )

                Spacer(modifier = Modifier.height(6.dp))

                // Results list
                if (results.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        DsEmptyState(
                            icon = DsIconKind.Chat.vector,
                            title = stringResource(R.string.chat_history_drawer_no_conversations_found),
                            subtitle = if (query.isNotBlank()) stringResource(R.string.chat_history_drawer_no_chats_match_try_different_keywords_or, query.toString()) else stringResource(R.string.chat_history_drawer_no_chats_in_this_category)
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(results, key = { it.id }) { conv ->
                            val isSelected = conv.id == currentConversationId
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) AppColors.primary.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surfaceVariant.copy(
                                    alpha = 0.35f
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) AppColors.primary.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant.copy(
                                        alpha = 0.15f
                                    )
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onSelectConversation(conv.id)
                                        onDismiss()
                                    }
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = conv.title,
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isSelected) AppColors.primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        val rel = formatRelativeTime(conv.updatedAt)
                                        if (rel.isNotBlank()) {
                                            Text(
                                                text = rel,
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                            )
                                        }
                                    }

                                    val convSummary = conv.summary
                                    if (!convSummary.isNullOrBlank()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = convSummary,
                                            fontSize = 11.5.sp,
                                            lineHeight = 15.sp,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (conv.workspaceUri.isNotBlank()) {
                                            val clean = conv.workspaceUri.removePrefix("file://").trimEnd('/')
                                            val name = java.io.File(clean).name.ifBlank { "Workspace" }
                                            Surface(
                                                shape = RoundedCornerShape(4.dp),
                                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = DsRoundedIcons.Folder,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(11.dp),
                                                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                                    )
                                                    Text(
                                                        text = name,
                                                        fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                                    )
                                                }
                                            }
                                        }

                                        if (conv.modelId.isNotBlank()) {
                                            Surface(
                                                shape = RoundedCornerShape(4.dp),
                                                color = MaterialTheme.colorScheme.surfaceVariant
                                            ) {
                                                Text(
                                                    text = conv.modelId.substringAfterLast('/'),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                                )
                                            }
                                        }

                                        if (conv.stepCount > 0) {
                                            Text(
                                                text = stringResource(R.string.chat_history_drawer_turns, conv.stepCount.toString()),
                                                fontSize = 10.5.sp,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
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
