package ai.antigem.ui.drawer

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import androidx.compose.material.icons.filled.KeyboardDoubleArrowRight
import ai.antigem.ui.components.label
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.outlined.Person
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Create
import androidx.compose.material.icons.outlined.CopyAll
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.outlined.Layers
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.FolderOff
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import android.widget.Toast
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatHistoryDrawer(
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
    onTerminal: () -> Unit = {},
    onFiles: (() -> Unit)? = null,
    showExitConfirmDialog: Boolean = false,
    onDismissExit: () -> Unit = {}
) {
    var searchQuery by remember { mutableStateOf("") }
    var advancedQuery by remember { mutableStateOf<String?>(null) }
    var searchFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(isOpen) {
        if (!isOpen && searchFocused) {
            focusManager.clearFocus()
            keyboard?.hide()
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
    // the Ubuntu chroot in use: the Exit dialog asks whether it stops too (preset from its exit setting)
    val chrootInUse = remember(showExitConfirmDialog) { ai.antigem.data.local.chroot.ChrootManager.isActiveNow() }
    var stopChrootOnExit by remember(showExitConfirmDialog) {
        mutableStateOf(ai.antigem.data.local.chroot.ChrootManager.isActiveNow() &&
            ai.antigem.data.local.chroot.ChrootManager.exitBehavior(context) != ai.antigem.data.local.chroot.ChrootExitBehavior.KEEP_RUNNING)
    }
    // pinned chats (app level, by conversation id) sit at the top of the list
    remember { ai.antigem.data.preferences.PinnedChats.init(context) }
    val pinnedIds by ai.antigem.data.preferences.PinnedChats.ids.collectAsState()

    var teamsOnly by remember { mutableStateOf(false) }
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
    val scopedConversations = remember(conversations, agentFilter, showArchived, archivedIds, teamsOnly) {
        conversations.filter {
            (it.id in archivedIds) == showArchived &&
                (!teamsOnly || it.paseo) &&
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

    val allFilteredIds = remember(filtered) { filtered.map { it.id }.toSet() }

    // Map parentConversationId -> List<Conversation> (subagents)
    // Only if parentConversationId != null and parentConversationId is found in allFilteredIds!
    val subagentsByParent = remember(filtered, allFilteredIds) {
        filtered.filter { conv ->
            conv.parentConversationId != null &&
                    conv.parentConversationId != conv.id &&
                    conv.parentConversationId in allFilteredIds
        }.groupBy { it.parentConversationId!! }
    }

    // Top-level conversations (conversations without a valid parent in the list)
    // pinned ones first (a stable sort: both parts keep their usual newest-first order)
    val topLevelChats = remember(filtered, allFilteredIds, pinnedIds) {
        filtered.filter { conv ->
            val pId = conv.parentConversationId
            pId == null || pId == conv.id || !allFilteredIds.contains(pId)
        }.sortedByDescending { it.id in pinnedIds }
    }

    var expandedParentIds by remember { mutableStateOf(setOf<String>()) }

    // Auto expand all ancestor parents if current conversation is a nested subagent or parent with subagents
    LaunchedEffect(currentConversationId) {
        if (!currentConversationId.isNullOrBlank()) {
            val toExpand = mutableSetOf<String>()
            val curr = conversations.find { it.id == currentConversationId }
            if (curr != null) {
                // If current has subagents, expand it
                if (conversations.any { it.parentConversationId == curr.id }) {
                    toExpand.add(curr.id)
                }
                // Walk up the parent chain to expand all ancestors (nested parent of parent)
                var pId = curr.parentConversationId
                while (!pId.isNullOrBlank()) {
                    val parentConv = conversations.find { it.id == pId }
                    if (parentConv != null) {
                        toExpand.add(parentConv.id)
                        pId = parentConv.parentConversationId
                    } else {
                        break
                    }
                }
            }
            if (toExpand.isNotEmpty()) {
                expandedParentIds = expandedParentIds + toExpand
            }
        }
    }

    // grouped by workspace: pinned chats get their own "Pinned" group above the workspaces
    val grouped = remember(topLevelChats, pinnedIds) {
        topLevelChats.groupBy { conv ->
            if (conv.id in pinnedIds) {
                PINNED_GROUP
            } else if (conv.workspaceUri.isNotBlank()) {
                val clean = conv.workspaceUri.removePrefix("file://").trimEnd('/')
                java.io.File(clean).name.ifBlank { "Workspace" }
            } else {
                NO_WORKSPACE_GROUP
            }
        }
    }
    var expandedGroups by remember { mutableStateOf(setOf<String>()) }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(searchQuery, agentFilter, teamsOnly, showArchived) {
        if (isOpen && listState.firstVisibleItemIndex > 0) listState.scrollToItem(1)
    }

    if (instanceToTerminate != null) {
        val (inst, title) = instanceToTerminate!!
        AlertDialog(
            onDismissRequest = { instanceToTerminate = null },
            title = { Text(stringResource(R.string.chat_history_drawer_active_cli_process), fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.chat_history_drawer_a_live_antigravity_cli_process_is_running),
                        fontSize = 13.5.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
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
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.chat_history_drawer_terminate_this_instance_to_immediately_free_ram),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onTerminateInstance(inst.conversationId)
                        instanceToTerminate = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.chat_history_drawer_terminate_free_ram), fontSize = 13.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { instanceToTerminate = null }) {
                    Text(stringResource(R.string.chat_history_drawer_keep_running), fontSize = 13.sp)
                }
            }
        )
    }

    if (showExitConfirmDialog) {
        AlertDialog(
            onDismissRequest = { onDismissExit() },
            icon = {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.PowerSettingsNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(24.dp)
                    )
                }
            },
            title = {
                Text(
                    text = stringResource(R.string.chat_history_drawer_exit_antigem),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(
                            if (chrootInUse) R.string.chat_history_drawer_exit_keeps_chroot_running
                            else R.string.chat_history_drawer_do_you_want_to_exit_the_app
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 20.sp
                    )
                    // the Ubuntu chroot runs outside the app: keep it working, or stop it too (this exit only)
                    if (chrootInUse) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 8.dp).clickable { stopChrootOnExit = !stopChrootOnExit }
                        ) {
                            Checkbox(checked = stopChrootOnExit, onCheckedChange = { stopChrootOnExit = it })
                            Text(
                                stringResource(
                                    if (stopChrootOnExit) R.string.chat_history_drawer_also_stop_chroot
                                    else R.string.chat_history_drawer_keep_chroot_running
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDismissExit()
                        if (chrootInUse) {
                            val saved = ai.antigem.data.local.chroot.ChrootManager.exitBehavior(context)
                            ai.antigem.data.local.chroot.ChrootManager.exitOverride = when {
                                !stopChrootOnExit -> ai.antigem.data.local.chroot.ChrootExitBehavior.KEEP_RUNNING
                                saved != ai.antigem.data.local.chroot.ChrootExitBehavior.KEEP_RUNNING -> saved
                                else -> ai.antigem.data.local.chroot.ChrootExitBehavior.STOP_ALL
                            }
                        }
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
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.chat_history_drawer_exit_app), fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { onDismissExit() },
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(stringResource(R.string.accounts_ui_cancel), fontSize = 13.5.sp)
                }
            },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(18.dp)
        )
    }

    if (conversationToDelete != null) {
        val targetConv = conversationToDelete!!
        AlertDialog(
            onDismissRequest = { conversationToDelete = null },
            icon = {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(24.dp)
                    )
                }
            },
            title = {
                Text(
                    text = stringResource(R.string.chat_history_drawer_delete_conversation),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.chat_history_drawer_are_you_sure_you_want_to_delete, (targetConv.title.ifBlank { stringResource(R.string.main_ui_this_conversation) }).toString()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 20.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val id = targetConv.id
                        conversationToDelete = null
                        ai.antigem.data.preferences.PinnedChats.setPinned(id, false)
                        onDeleteConversation(id)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.browser_screen_delete), fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { conversationToDelete = null },
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(stringResource(R.string.accounts_ui_cancel), fontSize = 13.5.sp)
                }
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(18.dp)
        )
    }

    val colors = MaterialTheme.colorScheme
    val canvas = dsGroupedCanvasColor()
    val card = dsGroupedCardColor()
    ModalDrawerSheet(
        modifier = modifier.fillMaxWidth(),
        drawerShape = RectangleShape,
        drawerContainerColor = canvas,
        drawerContentColor = colors.onBackground,
        drawerTonalElevation = 0.dp
    ) {
        MaterialTheme(colorScheme = colors) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(top = 12.dp, bottom = 8.dp)) {
            val isEngineConnecting = agyEnabled && (systemConnectionState.status == ai.antigem.data.remote.SystemStatus.STARTING ||
                    systemConnectionState.status == ai.antigem.data.remote.SystemStatus.ACQUIRING_CSRF ||
                    (systemConnectionState.status == ai.antigem.data.remote.SystemStatus.OFFLINE && isInitialGracePeriod)) && conversations.isEmpty()
            val showSkeleton =
                agyEnabled && (!hasReceivedInitialSync || isLoading) && conversations.isEmpty() && errorMessage.isNullOrBlank()

            val state = when {
                isEngineConnecting -> "engine_warming"
                showSkeleton -> "loading"
                !errorMessage.isNullOrBlank() && conversations.isEmpty() -> "error"
                filtered.isEmpty() -> "empty"
                else -> "content"
            }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.weight(1f).fillMaxWidth().drawWithContent {
                    drawContent()
                    if (listState.canScrollForward) {
                        val fade = 28.dp.toPx().coerceAtMost(size.height)
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(canvas.copy(alpha = 0f), canvas),
                                startY = size.height - fade,
                                endY = size.height
                            ),
                            topLeft = Offset(0f, size.height - fade),
                            size = Size(size.width, fade)
                        )
                    }
                }
            ) {
                item("history-intro") {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            HistoryCircleButton(Icons.Outlined.Person, stringResource(R.string.accounts_ui_accounts),
                                card, colors.onSurface, onAccounts)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.app_name), Modifier.weight(1f),
                                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            HistoryCircleButton(Icons.Default.KeyboardDoubleArrowRight,
                                stringResource(R.string.chat_history_drawer_back_to_conversation),
                                card, colors.onSurface, onClose)
                        }

                        Column(
                            Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            val shortcutCount = if (onFiles != null) 4 else 3
                            DrawerShortcut(Icons.Outlined.FolderOpen, stringResource(R.string.agy_cloud_ui_projects),
                                0, shortcutCount, onClick = onProjects)
                            DrawerShortcut(Icons.Outlined.AccountTree, stringResource(R.string.chat_history_drawer_team),
                                1, shortcutCount, selected = teamsOnly, onClick = {
                                    agentFilter = null
                                    teamsOnly = !teamsOnly
                                    if (showArchived) onToggleShowArchived(false)
                                })
                            DrawerShortcut(Icons.Outlined.Terminal, stringResource(R.string.settings_section_terminal_title),
                                2, shortcutCount, onClick = onTerminal)
                            onFiles?.let { DrawerShortcut(Icons.Outlined.CopyAll, stringResource(R.string.chat_history_drawer_files),
                                3, shortcutCount, onClick = it) }
                        }
                    }
                }
                stickyHeader(key = "history-filters") {
                    Column(
                        Modifier.fillMaxWidth().background(canvas).padding(top = 6.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(if (showArchived) R.string.main_ui_show_archived_chats
                                    else if (teamsOnly) R.string.chat_history_drawer_team else R.string.chat_history_drawer_history_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            DrawerFilter(
                                stringResource(if (showArchived) R.string.main_ui_show_chats else R.string.main_ui_show_archived_chats),
                                showArchived,
                                {
                                    teamsOnly = false
                                    agentFilter = null
                                    onToggleShowArchived(!showArchived)
                                }
                            ) {
                                Icon(if (showArchived) Icons.Outlined.Unarchive else Icons.Outlined.Archive,
                                    null, Modifier.size(19.dp),
                                    tint = if (showArchived) dsOnHighContrastFill() else colors.onSurfaceVariant)
                            }
                        }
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
                        val selectedFilterIndex = if (showArchived || teamsOnly) -1
                            else filterAgents.indexOfFirst { it == agentFilter }
                        ai.antigem.ui.designsystem.DsSlidingSelector(
                            options = filterOptions,
                            selected = selectedFilterIndex,
                            onSelect = { index ->
                                val agent = filterAgents.getOrNull(index)
                                if (showArchived) onToggleShowArchived(false)
                                teamsOnly = false
                                agentFilter = agent
                            },
                            modifier = Modifier.fillMaxWidth(),
                            style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                            containerColor = card,
                            equalWidth = true,
                            contentPadding = PaddingValues(3.dp),
                            itemSpacing = 2.dp,
                            itemContentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp),
                            minItemHeight = 36.dp
                        ) { option, _, contentColor ->
                            val agent = filterAgents.getOrNull(option.value)
                            if (agent == null) {
                                Icon(Icons.Outlined.Layers, null, Modifier.size(20.dp), tint = contentColor)
                            } else {
                                AgentBrandLogo(
                                    agent = agent,
                                    size = 20.dp,
                                    tone = BrandLogoTone.AdaptiveMonochrome,
                                    tint = contentColor
                                )
                            }
                        }
                    }
                }
                if (state != "content") {
                    item("history-state") {
                        when (state) {
                            "engine_warming" -> {
                                DrawerEngineWarmingUpView()
                            }

                            "loading" -> {
                                SidebarChatListSkeleton()
                            }

                            "error" -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.chat_history_drawer_unable_to_load_chats),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = errorMessage ?: stringResource(R.string.chat_history_drawer_connection_error),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                        fontSize = 12.sp
                                    )
                                    Spacer(modifier = Modifier.height(12.dp))
                                    Button(
                                        onClick = onRetry,
                                        shape = RoundedCornerShape(8.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                    ) {
                                        Text(stringResource(R.string.chat_screen_retry), fontSize = 12.5.sp)
                                    }
                                }
                            }

                            "empty" -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(top = 40.dp),
                                    contentAlignment = Alignment.TopCenter
                                ) {
                                    Text(
                                        text = if (teamsOnly && searchQuery.isBlank()) stringResource(R.string.chat_history_drawer_no_team_chats)
                                            else if (searchQuery.isNotBlank()) stringResource(R.string.chat_history_drawer_no_chats_found_matching, (if (showArchived) "archived " else "").toString(), searchQuery.toString())
                                            else if (showArchived) stringResource(R.string.chat_history_drawer_no_archived_chats_archive_a_chat_from)
                                            else stringResource(R.string.chat_history_drawer_no_recent_chats),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                        modifier = Modifier.padding(horizontal = 24.dp),
                                        fontSize = 13.5.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                    )
                                }
                            }
                            else -> Unit
                        }
                    }
                } else {
                    if (!groupByWorkspace) {
                        val visibleTree =
                            buildVisibleChatTree(topLevelChats, subagentsByParent, expandedParentIds)
                        val firstPinnedId = visibleTree.firstOrNull {
                            it.depth == 0 && it.conv.id in pinnedIds
                        }?.conv?.id
                        items(visibleTree, key = { it.conv.id }) { item ->
                            val conv = item.conv
                            val isSelected = conv.id == currentConversationId
                            val activeInst = activeInstances.find { it.conversationId == conv.id }
                            val phase = runStates[conv.id]?.phase?.takeUnless { it == AgentRunPhase.IDLE }
                            val isActivelyRunning = phase?.isActive
                                ?: (conv.isRunning && (systemConnectionState.isHubOnline || conv.agent != ai.antigem.domain.model.AgentKind.AGY))
                            val isScheduledOrBackground = phase == null && systemConnectionState.isHubOnline &&
                                !isActivelyRunning && (conv.notFullyIdle || conv.hasActivity || activeInst != null)

                            if (conv.id == firstPinnedId) {
                                Text(
                                    stringResource(R.string.upgrade_201_chat_pinned), modifier = Modifier.padding(start = 10.dp, top = 9.dp, bottom = 3.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant
                                )
                            }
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
                                    if (item.subagents.isNotEmpty()) {
                                        expandedParentIds = expandedParentIds + conv.id
                                    }
                                    Log.d(
                                        "CHAT_OPEN_DEBUG",
                                        "📂 [Drawer] User clicked conversation: id=${conv.id}, title='${conv.title}'"
                                    )
                                    onSelectConversation(conv.id)
                                },
                                onForkConversation = onForkConversation,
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
                    } else {
                        grouped.forEach { (groupName, chats) ->
                            val isExpanded = expandedGroups.contains(groupName)
                            val displayChats = if (isExpanded) chats else chats.take(5)

                            item(key = "hdr_$groupName") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (chats.size > 5) {
                                                Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable {
                                                        expandedGroups =
                                                            if (isExpanded) expandedGroups - groupName else expandedGroups + groupName
                                                    }
                                            } else Modifier
                                        )
                                        .padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = when (groupName) {
                                            PINNED_GROUP -> Icons.Outlined.PushPin
                                            NO_WORKSPACE_GROUP -> Icons.Outlined.FolderOff
                                            else -> Icons.Default.Folder
                                        },
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(7.dp))
                                    Text(
                                        text = when (groupName) {
                                            PINNED_GROUP -> stringResource(R.string.upgrade_201_chat_pinned)
                                            NO_WORKSPACE_GROUP -> stringResource(R.string.chat_history_drawer_no_workspace)
                                            else -> groupName
                                        },
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurfaceVariant,
                                        letterSpacing = 0.2.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "${chats.size}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                    if (chats.size > 5) {
                                        Spacer(modifier = Modifier.weight(1f))
                                        Icon(
                                            imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                            contentDescription = null,
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }

                            val groupTree =
                                buildVisibleChatTree(displayChats, subagentsByParent, expandedParentIds)
                            items(groupTree, key = { it.conv.id }) { item ->
                                val conv = item.conv
                                val isSelected = conv.id == currentConversationId
                                val activeInst = activeInstances.find { it.conversationId == conv.id }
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
                                        if (item.subagents.isNotEmpty()) {
                                            expandedParentIds = expandedParentIds + conv.id
                                        }
                                        Log.d(
                                            "CHAT_OPEN_DEBUG",
                                            "📂 [Drawer Compact] User clicked conversation: id=${conv.id}, title='${conv.title}'"
                                        )
                                        onSelectConversation(conv.id)
                                    },
                                    onForkConversation = onForkConversation,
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

                            if (chats.size > 5) {
                                item(key = "more_$groupName") {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .padding(start = 12.dp, top = 2.dp, bottom = 4.dp)
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable {
                                                expandedGroups =
                                                    if (isExpanded) expandedGroups - groupName else expandedGroups + groupName
                                            }
                                            .padding(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = if (isExpanded) stringResource(R.string.chat_history_drawer_show_less) else stringResource(R.string.chat_history_drawer_show_more, (chats.size - 5).toString()),
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = AppColors.primary
                                        )
                                        Spacer(modifier = Modifier.width(2.dp))
                                        Icon(
                                            imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                            contentDescription = null,
                                            tint = AppColors.primary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().imePadding().padding(top = 6.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HistorySearch(
                    searchQuery,
                    onQueryChange = {
                        searchQuery = it
                        onSearchQueryChange(it)
                    },
                    hint = stringResource(R.string.browser_screen_search),
                    modifier = Modifier.weight(1f).onFocusChanged { searchFocused = it.hasFocus },
                    onSearch = {
                        focusManager.clearFocus()
                        keyboard?.hide()
                        advancedQuery = searchQuery
                    }
                )
                HistoryCircleButton(Icons.Outlined.Settings, stringResource(R.string.chat_history_drawer_settings),
                    card, colors.onSurface, onOpenSettings)
                HistoryCircleButton(Icons.Outlined.Create, stringResource(R.string.main_ui_new_chat_title),
                    card, colors.onSurface, onNewChat)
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

@Composable
private fun HistoryCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    background: Color,
    tint: Color,
    onClick: () -> Unit
) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp).background(background, CircleShape)) {
        Icon(icon, label, Modifier.size(23.dp), tint = tint)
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
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        decorationBox = { input ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CircleShape)
                    .background(dsGroupedCardColor()).padding(start = 12.dp, end = if (query.isBlank()) 12.dp else 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Search, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
                Box(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    if (query.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    input()
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Default.Close, stringResource(R.string.custom_system_prompt_dialog_clear), Modifier.size(16.dp))
                    }
                }
            }
        }
    )
}

@Composable
private fun DrawerFilter(label: String, selected: Boolean, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Box(
        Modifier.size(42.dp).clip(CircleShape)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.size(34.dp).background(if (selected) dsHighContrastFill() else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center
        ) { icon() }
    }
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
            .heightIn(min = 56.dp).padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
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

private data class VisibleChatTreeItem(
    val conv: Conversation,
    val depth: Int,
    val subagents: List<Conversation>,
    val isExpanded: Boolean
)

private fun buildVisibleChatTree(
    rootChats: List<Conversation>,
    subagentsByParent: Map<String, List<Conversation>>,
    expandedParentIds: Set<String>,
    depth: Int = 0
): List<VisibleChatTreeItem> {
    val result = mutableListOf<VisibleChatTreeItem>()
    for (conv in rootChats) {
        val children = subagentsByParent[conv.id] ?: emptyList()
        val isExpanded = expandedParentIds.contains(conv.id)
        result.add(
            VisibleChatTreeItem(
                conv = conv,
                depth = depth,
                subagents = children,
                isExpanded = isExpanded
            )
        )
        if (isExpanded && children.isNotEmpty()) {
            result.addAll(
                buildVisibleChatTree(
                    rootChats = children,
                    subagentsByParent = subagentsByParent,
                    expandedParentIds = expandedParentIds,
                    depth = depth + 1
                )
            )
        }
    }
    return result
}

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
    onRequestDelete: (Conversation) -> Unit,
    onTerminateInstance: (ai.antigem.data.remote.AgyActiveInstance, String) -> Unit,
    /** Pinned to the top of the list: a small pin shows next to the time. */
    isPinned: Boolean = false,
    /** Pins / unpins from the ⋮ menu; null (sub-agent rows) hides the item. */
    onTogglePin: (() -> Unit)? = null,
    claudeActions: ClaudeDrawerActions? = null
) {
    val isSubagent = depth > 0
    val startPadding = if (isSubagent) (8 + (depth * 12)).dp else 0.dp
    val statusDotColor = when {
        isActivelyRunning -> ai.antigem.theme.AppColors.success
        isScheduledOrBackground -> ai.antigem.theme.AppColors.warning
        else -> null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = startPadding,
                end = 0.dp,
                top = 1.dp,
                bottom = 1.dp
            )
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (isSelected) dsSoftSelectedFill()
                else Color.Transparent
            )
            .clickable {
                Log.d("CHAT_OPEN_DEBUG", "📂 [Drawer Row] User clicked: id=${conv.id}, title='${conv.title}'")
                onSelectConversation(conv.id)
            }
            .heightIn(min = 64.dp)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isSubagent) {
            Icon(
                Icons.AutoMirrored.Filled.CallSplit,
                stringResource(R.string.chat_history_drawer_subagent),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(8.dp))
        } else if (conv.isCloud || showAgentLogo) {
            if (conv.isCloud) {
                Icon(Icons.Outlined.Cloud, stringResource(R.string.chat_history_drawer_cloud_chat),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            } else {
                Box(Modifier.semantics { contentDescription = conv.agent.label() }) {
                    AgentBrandLogo(conv.agent, size = 18.dp, tone = BrandLogoTone.BrandColor)
                }
            }
            Spacer(Modifier.width(8.dp))
        }

        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f).padding(end = 6.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = displayName,
                    style = if (isSubagent) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (conv.updatedAt > 0L) {
                    Text(
                        historyDate(conv.updatedAt),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (subagents.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSubagentsExpanded) AppColors.primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant.copy(
                            alpha = 0.7f
                        ),
                        border = BorderStroke(
                            1.dp,
                            if (isSubagentsExpanded) AppColors.primary.copy(alpha = 0.4f) else Color.Transparent
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onToggleSubagents?.invoke() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${subagents.size}",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSubagentsExpanded) AppColors.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.width(2.dp))
                            Icon(
                                imageVector = if (isSubagentsExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                contentDescription = if (isSubagentsExpanded) stringResource(R.string.chat_history_drawer_collapse_subagents) else stringResource(R.string.chat_history_drawer_expand_subagents),
                                tint = if (isSubagentsExpanded) AppColors.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }

                if (isPinned) {
                    Icon(
                        imageVector = Icons.Outlined.PushPin,
                        contentDescription = stringResource(R.string.upgrade_201_chat_pinned),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                        modifier = Modifier.size(12.dp)
                    )
                }

            }
        }

        Spacer(modifier = Modifier.width(4.dp))

        if (activeInst != null) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = ai.antigem.theme.AppColors.success.copy(alpha = 0.15f),
                border = BorderStroke(1.dp, ai.antigem.theme.AppColors.success.copy(alpha = 0.5f)),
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
                            .background(ai.antigem.theme.AppColors.success, CircleShape)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "运行中",
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = ai.antigem.theme.AppColors.success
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

        var menuExpanded by remember { mutableStateOf(false) }
        var showRename by remember { mutableStateOf(false) }
        val isClaudeConv = conv.agent == ai.antigem.domain.model.AgentKind.CLAUDE
        // Claude Code and OpenCode chats: renamed, exported and shared through claudeActions (routed by agent)
        val isAgentConv = conv.agent != ai.antigem.domain.model.AgentKind.AGY
        val clipboardManager = LocalClipboardManager.current
        val context = LocalContext.current

        val scope = rememberCoroutineScope()
        val snackbarHostState = ai.antigem.ui.components.LocalSnackbarHostState.current

        if (showRename && claudeActions != null) {
            var newTitle by remember { mutableStateOf(conv.title) }
            AlertDialog(
                onDismissRequest = { showRename = false },
                title = { Text(stringResource(R.string.chat_history_drawer_rename_chat), fontWeight = FontWeight.Bold) },
                text = {
                    OutlinedTextField(value = newTitle, onValueChange = { newTitle = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                },
                confirmButton = {
                    TextButton(onClick = {
                        claudeActions.rename(conv.id, newTitle)
                        showRename = false
                    }, enabled = newTitle.isNotBlank()) { Text(stringResource(R.string.claude_providers_page_save)) }
                },
                dismissButton = { TextButton(onClick = { showRename = false }) { Text(stringResource(R.string.accounts_ui_cancel)) } }
            )
        }

        // a read-only chat (a Claude Code subagent) has nothing to do but open it
        if (!conv.readOnly) Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.size(26.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = stringResource(R.string.chat_history_drawer_options),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    modifier = Modifier.size(17.dp)
                )
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                shape = RoundedCornerShape(12.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
                modifier = Modifier.widthIn(min = 210.dp)
            ) {
                if (onTogglePin != null) {
                    DropdownMenuItem(
                        text = { Text(if (isPinned) stringResource(R.string.upgrade_201_chat_unpin) else stringResource(R.string.upgrade_201_chat_pin_to_top), fontSize = 13.5.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.PushPin,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onTogglePin()
                            AppToastHelper.showToast(context.getString(if (isPinned) R.string.upgrade_201_chat_chat_unpinned else R.string.upgrade_201_chat_chat_pinned), ChatToastType.SUCCESS)
                        }
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_copy_conversation_id), fontSize = 13.5.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.ContentCopy,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        clipboardManager.setText(AnnotatedString(conv.id))
                        AppToastHelper.showToast(context.getString(R.string.main_ui_conversation_id_copied), ChatToastType.SUCCESS)
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_fork_conversation), fontSize = 13.5.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.CallSplit,
                            contentDescription = null,
                            tint = AppColors.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onForkConversation(conv.id)
                    }
                )
                if (claudeActions != null) {  // every agent: AGY renames go to the daemon annotations
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.agy_cloud_ui_rename), fontSize = 13.5.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Edit,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            showRename = true
                        }
                    )
                }
                if (isClaudeConv && claudeActions != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_history_drawer_restart_chat), fontSize = 13.5.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            claudeActions.restart(conv.id) { msg ->
                                scope.launch { android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show() }
                            }
                        }
                    )
                }
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_export_markdown_md), fontSize = 13.5.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Description,
                            contentDescription = null,
                            tint = AppColors.info,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_exporting_markdown), ai.antigem.ui.components.ChatToastType.INFO)
                        scope.launch(Dispatchers.IO) {
                            ConversationExportHelper.exportConversation(
                                context = context,
                                conversationId = conv.id,
                                title = conv.title,
                                activeMessages = if (isAgentConv) claudeActions?.loadMessages?.invoke(conv.id) else null,
                                format = ConversationExportHelper.ExportFormat.MARKDOWN,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_export_standalone_html), fontSize = 13.5.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Code,
                            contentDescription = null,
                            tint = ai.antigem.theme.AppColors.success,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_exporting_html), ai.antigem.ui.components.ChatToastType.INFO)
                        scope.launch(Dispatchers.IO) {
                            ConversationExportHelper.exportConversation(
                                context = context,
                                conversationId = conv.id,
                                title = conv.title,
                                activeMessages = if (isAgentConv) claudeActions?.loadMessages?.invoke(conv.id) else null,
                                format = ConversationExportHelper.ExportFormat.HTML,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.share_text), fontSize = 13.5.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Share,
                            contentDescription = null,
                            tint = AppColors.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_preparing_antigem_share), ai.antigem.ui.components.ChatToastType.INFO)
                        scope.launch(Dispatchers.IO) {
                            ConversationShareHelper.shareConversation(
                                context = context,
                                conversationId = conv.id,
                                title = conv.title,
                                activeMessages = if (isAgentConv) claudeActions?.loadMessages?.invoke(conv.id) else null,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    }
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
                if (claudeActions != null) {
                    DropdownMenuItem(
                        text = { Text(if (conv.archived) stringResource(R.string.chat_history_drawer_unarchive) else stringResource(R.string.chat_history_drawer_archive), fontSize = 13.5.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (conv.archived) Icons.Outlined.Unarchive else Icons.Outlined.Archive,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            claudeActions.archive(conv.id, !conv.archived)
                            AppToastHelper.showToast(if (conv.archived) context.getString(R.string.main_ui_chat_unarchived) else context.getString(R.string.main_ui_chat_archived), ChatToastType.SUCCESS)
                        }
                    )
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(R.string.chat_history_drawer_delete_conversation_2),
                            fontSize = 13.5.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onRequestDelete(conv)
                    }
                )
            }
        }
    }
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

    Dialog(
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
                                .background(AppColors.primary.copy(alpha = 0.15f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                tint = AppColors.primary,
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

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.accounts_ui_close),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Search input bar
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(
                        1.5.dp,
                        if (query.isNotBlank()) AppColors.primary else MaterialTheme.colorScheme.outlineVariant.copy(
                            alpha = 0.3f
                        )
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = if (query.isNotBlank()) AppColors.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                alpha = 0.6f
                            ),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            ),
                            cursorBrush = SolidColor(AppColors.primary),
                            modifier = Modifier.weight(1f),
                            decorationBox = { innerTextField ->
                                if (query.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.chat_history_drawer_search_by_title_topic_or_model),
                                        fontSize = 13.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    )
                                }
                                innerTextField()
                            }
                        )
                        if (query.isNotEmpty()) {
                            IconButton(
                                onClick = { query = "" },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }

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
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isSelected) AppColors.primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant.copy(
                                alpha = 0.35f
                            ),
                            border = BorderStroke(
                                1.dp,
                                if (isSelected) AppColors.primary else MaterialTheme.colorScheme.outlineVariant.copy(
                                    alpha = 0.2f
                                )
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { selectedTimeFilter = timeLabel }
                        ) {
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
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (isSelected) AppColors.primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant.copy(
                                    alpha = 0.35f
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) AppColors.primary else MaterialTheme.colorScheme.outlineVariant.copy(
                                        alpha = 0.2f
                                    )
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { selectedWorkspaceFilter = wsName }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (wsName != "All") {
                                        Icon(
                                            imageVector = Icons.Default.Folder,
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
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ChatBubbleOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                modifier = Modifier.size(40.dp)
                            )
                            Text(
                                text = stringResource(R.string.chat_history_drawer_no_conversations_found),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (query.isNotBlank()) stringResource(R.string.chat_history_drawer_no_chats_match_try_different_keywords_or, query.toString()) else stringResource(R.string.chat_history_drawer_no_chats_in_this_category),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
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
                                        Log.d(
                                            "CHAT_OPEN_DEBUG",
                                            "📂 [Drawer Dialog] User clicked: id=${conv.id}, title='${conv.title}'"
                                        )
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
                                                        imageVector = Icons.Default.Folder,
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
                                                color = AppColors.primary.copy(alpha = 0.1f)
                                            ) {
                                                Text(
                                                    text = conv.modelId.substringAfterLast('/'),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = AppColors.primary,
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
    val archive: (String, Boolean) -> Unit = { _, _ -> }
)
