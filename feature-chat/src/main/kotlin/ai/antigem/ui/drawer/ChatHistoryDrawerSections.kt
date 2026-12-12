package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.DrawerEngineWarmingUpView
import ai.antigem.ui.components.SidebarChatListSkeleton
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsPillSearchField
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun ChatHistoryDrawerIntro(
    isOpen: Boolean,
    searchActive: Boolean,
    searchQuery: String,
    searchFocusRequester: FocusRequester,
    card: Color,
    colors: ColorScheme,
    paseoEnabled: Boolean,
    teamsOnly: Boolean,
    onSearchQueryChange: (String) -> Unit,
    onSearchFocusChange: (Boolean) -> Unit,
    onSubmitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onOpenSearch: () -> Unit,
    onAccounts: () -> Unit,
    onClose: () -> Unit,
    onProjects: () -> Unit,
    onToggleTeams: () -> Unit,
    onTerminal: () -> Unit,
    onFiles: (() -> Unit)?,
    onOpenUnifiedHistory: (() -> Unit)?,
    onRequestKeyboardShow: () -> Unit
) {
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
                            onQueryChange = onSearchQueryChange,
                            hint = stringResource(R.string.browser_screen_search),
                            modifier = Modifier.weight(1f).focusRequester(searchFocusRequester)
                                .onFocusChanged { onSearchFocusChange(it.hasFocus) },
                            onSearch = onSubmitSearch
                        )
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Close,
                            contentDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                            containerColor = card,
                            separatedSurface = true,
                            contentColor = colors.onSurface,
                            onClick = onClearSearch
                        )
                    }
                    LaunchedEffect(Unit) {
                        searchFocusRequester.requestFocus()
                        onRequestKeyboardShow()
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
                        onClick = onOpenSearch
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
                shortcutIndex++, shortcutCount, onClick = onProjects)
            if (paseoEnabled) {
                DrawerShortcut(DsRoundedIcons.Branch, stringResource(R.string.chat_history_drawer_team),
                    shortcutIndex++, shortcutCount, selected = teamsOnly, onClick = onToggleTeams)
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
            .heightIn(min = 44.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(label, style = AgclioDesign.typography.rowTitle)
    }
}

@Composable
internal fun ChatHistoryDrawerStickyHeader(
    canvas: Color,
    colors: ColorScheme,
    teamsOnly: Boolean,
    selectedTeam: PaseoTeam?,
    workspaceHistory: Pair<String, String>?,
    showArchived: Boolean,
    searching: Boolean,
    groupByWorkspace: Boolean,
    expandedParentIds: Set<String>,
    visibleAgents: List<AgentKind>,
    agentFilter: AgentKind?,
    grouped: Map<String, List<Conversation>>,
    openGroups: Set<String>,
    onBackFromTeams: () -> Unit,
    onBackFromWorkspace: () -> Unit,
    onCollapseAllParents: () -> Unit,
    onToggleShowArchived: () -> Unit,
    onSelectAgentFilter: (AgentKind?) -> Unit,
    onToggleAllWorkspaces: (Boolean) -> Unit
) {
    val stickyScrim = remember(canvas) {
        Brush.verticalGradient(
            0f to canvas,
            0.84f to canvas.copy(alpha = 0.94f),
            1f to Color.Transparent
        )
    }
    Column(
        Modifier.fillMaxWidth().background(stickyScrim).padding(top = 2.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (teamsOnly) {
                DsIconButton(DsRoundedIcons.Back, stringResource(android.R.string.cancel), onClick = onBackFromTeams)
            }
            if (workspaceHistory != null && !teamsOnly) {
                DsIconButton(DsRoundedIcons.Back, stringResource(R.string.chat_history_drawer_back_to_workspaces), onClick = onBackFromWorkspace)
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
                DsIconButton(DsRoundedIcons.Up, stringResource(R.string.chat_history_drawer_collapse_all), onClick = onCollapseAllParents)
            }
            if (!teamsOnly) {
                DsIconButton(
                    icon = if (showArchived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                    label = stringResource(if (showArchived) R.string.chat_history_drawer_back_to_chats else R.string.chat_history_drawer_archive_short),
                    tint = colors.onSurfaceVariant,
                    onClick = onToggleShowArchived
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
                    onSelectAgentFilter(agent)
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
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val detail = workspaceHistory
                if (detail == null) {
                    Text(
                        text = stringResource(R.string.chat_history_drawer_workspaces),
                        style = AgclioDesign.typography.sectionTitle,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    DsRollingText(
                        text = stringResource(R.string.chat_history_drawer_conversation_count, grouped[detail.first]?.size ?: 0),
                        style = AgclioDesign.typography.sectionTitle,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (detail == null && !searching) {
                    val anyOpen = grouped.keys.any { it in openGroups }
                    val toggleInteraction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .pressScaleFeedback(toggleInteraction)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(
                                interactionSource = toggleInteraction,
                                indication = null,
                                onClick = { onToggleAllWorkspaces(anyOpen) }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (anyOpen) DsRoundedIcons.Up else DsRoundedIcons.Down,
                            contentDescription = stringResource(if (anyOpen) R.string.chat_history_drawer_collapse_workspaces else R.string.chat_history_drawer_expand_all),
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

internal fun LazyListScope.chatHistoryTeamsSection(
    paseoConnected: Boolean,
    paseoDirectoryReady: Boolean,
    paseoError: String?,
    teams: List<PaseoTeam>,
    selectedTeam: PaseoTeam?,
    searchQuery: String,
    colors: ColorScheme,
    onOpenPaseoSettings: () -> Unit,
    onNewTeamChat: () -> Unit,
    onSelectConversation: (String) -> Unit,
    onSelectTeam: (String) -> Unit
) {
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
                onClick = { onSelectTeam(team.root.id) }
            )
        }
    }
}

@Composable
internal fun ChatHistoryDrawerStatusView(
    state: String,
    searchQuery: String,
    showArchived: Boolean,
    errorMessage: String? = null,
    onRetry: (() -> Unit)? = null
) {
    when (state) {
        "engine_warming" -> {
            DrawerEngineWarmingUpView()
        }

        "loading" -> {
            SidebarChatListSkeleton()
        }

        "error" -> {
            DsEmptyState(
                icon = DsRoundedIcons.Warning,
                title = errorMessage.orEmpty().ifBlank { stringResource(R.string.chat_history_drawer_no_recent_chats) },
                actionLabel = if (onRetry != null) stringResource(R.string.agclio_connection_retry) else null,
                onAction = onRetry
            )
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

internal fun LazyListScope.chatHistoryWorkspaceGroupsSection(
    grouped: Map<String, List<Conversation>>,
    openGroups: Set<String>,
    searching: Boolean,
    selectedRootId: String?,
    groupLabels: Map<String, String>,
    duplicateLabels: Set<String>,
    subagentsByParent: Map<String, List<Conversation>>,
    visibleExpandedParents: Set<String>,
    swipedWorkspaceKey: String?,
    onSwipedWorkspaceKeyChange: (String?) -> Unit,
    onToggleGroupOpen: (String, Boolean) -> Unit,
    onShowWorkspaceDetails: (Triple<String, String, String?>) -> Unit,
    onOpenProjectInstructions: ((String) -> Unit)?,
    onOpenWorkspaceHistory: (String, String) -> Unit,
    card: Color,
    colors: ColorScheme,
    historyRow: @Composable (VisibleChatTreeItem) -> Unit
) {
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

        val groupTree =
            buildVisibleChatTree(displayChats, subagentsByParent, visibleExpandedParents)
        item(key = "hdr_$groupName") {
            WorkspaceGroupHeader(
                groupName = groupName,
                label = label,
                description = description,
                disambiguation = disambiguation,
                chatCount = chats.size,
                isOpenGroup = isOpenGroup,
                searching = searching,
                swipedWorkspaceKey = swipedWorkspaceKey,
                onSwipedWorkspaceKeyChange = onSwipedWorkspaceKeyChange,
                onToggleGroupOpen = { onToggleGroupOpen(groupName, isOpenGroup) },
                onShowWorkspaceDetails = onShowWorkspaceDetails,
                onOpenProjectInstructions = onOpenProjectInstructions,
                card = card,
                colors = colors,
                groupTree = groupTree,
                hasMore = hasMore,
                onOpenWorkspaceHistory = onOpenWorkspaceHistory,
                historyRow = historyRow
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LazyItemScope.WorkspaceGroupHeader(
    groupName: String,
    label: String,
    description: String,
    disambiguation: String?,
    chatCount: Int,
    isOpenGroup: Boolean,
    searching: Boolean,
    swipedWorkspaceKey: String?,
    onSwipedWorkspaceKeyChange: (String?) -> Unit,
    onToggleGroupOpen: () -> Unit,
    onShowWorkspaceDetails: (Triple<String, String, String?>) -> Unit,
    onOpenProjectInstructions: ((String) -> Unit)?,
    card: Color,
    colors: ColorScheme,
    groupTree: List<VisibleChatTreeItem>,
    hasMore: Boolean,
    onOpenWorkspaceHistory: (String, String) -> Unit,
    historyRow: @Composable (VisibleChatTreeItem) -> Unit
) {
    val workspaceClipboard = LocalClipboardManager.current
    val copyPathLabel = stringResource(R.string.project_context_copy_path)
    val projectInstructionsLabel = stringResource(R.string.project_context_title)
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
    val reducedMotion = AgclioDesign.reducedMotion
    val latestSwipedKey by rememberUpdatedState(swipedWorkspaceKey)
    val latestOnSwipedKeyChange by rememberUpdatedState(onSwipedWorkspaceKeyChange)
    val animatedOffsetPxState = animateFloatAsState(
        targetValue = targetOffsetPx,
        animationSpec = AppMotion.Springs.gentle(isDragging || reducedMotion),
        label = "ws_swipe_offset"
    )
    val showSwipeActions by remember { derivedStateOf { animatedOffsetPxState.value < -2f } }
    val rimCount = when {
        chatCount >= 3 -> 2
        chatCount == 2 -> 1
        else -> 0
    }
    val cardCorner = boundedWorkspaceCardCorner(AgclioDesign.radii.cardGroup, AgclioDesign.radii.cardGroup)
    val headerInteraction = remember { MutableInteractionSource() }
    val headerPressed by headerInteraction.collectIsPressedAsState()
    val headerCardColor by animateColorAsState(
        targetValue = if (headerPressed) colors.onSurface.copy(alpha = 0.045f).compositeOver(card) else card,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_header_press_tint",
    )
    val firstRimHeight by animateDpAsState(
        targetValue = if (!isOpenGroup && rimCount >= 1) 5.dp else 0.dp,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_depth_rim_1_height",
    )
    val secondRimHeight by animateDpAsState(
        targetValue = if (!isOpenGroup && rimCount >= 2) 5.dp else 0.dp,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_depth_rim_2_height",
    )
    val rimAlpha by animateFloatAsState(
        targetValue = if (!isOpenGroup && rimCount > 0) 1f else 0f,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_depth_rim_alpha",
    )
    Column(
        modifier = dsObjectItemMotion()
            .fillMaxWidth()
            .padding(top = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .pressScaleFeedback(headerInteraction)
            .clip(RoundedCornerShape(cardCorner))
            .background(card)
    ) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(headerCardColor)
    ) {
        if (canSwipe && showSwipeActions) {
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
                            onSwipedWorkspaceKeyChange(null)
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
                            onSwipedWorkspaceKeyChange(null)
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
                .offset { IntOffset(animatedOffsetPxState.value.roundToInt(), 0) }
                .background(headerCardColor)
                .then(
                    if (canSwipe) {
                        Modifier.pointerInput(groupName, revealWidthPx) {
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    isDragging = true
                                    dragOffsetPx = if (latestSwipedKey == groupName) -revealWidthPx else 0f
                                },
                                onHorizontalDrag = { change, dragAmount ->
                                    if (dragAmount < 0f || dragOffsetPx < 0f) {
                                        change.consume()
                                        dragOffsetPx = (dragOffsetPx + dragAmount).coerceIn(-revealWidthPx * 1.1f, 0f)
                                    }
                                },
                                onDragEnd = {
                                    isDragging = false
                                    latestOnSwipedKeyChange(if (dragOffsetPx < -revealWidthPx * 0.42f) groupName else null)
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
                    interactionSource = headerInteraction,
                    indication = null,
                    enabled = !searching,
                    onClick = {
                        if (swipedWorkspaceKey != null) {
                            onSwipedWorkspaceKeyChange(null)
                        } else {
                            onToggleGroupOpen()
                        }
                    },
                    onLongClick = if (groupName != PINNED_GROUP && groupName != NO_WORKSPACE_GROUP) {
                        {
                            onSwipedWorkspaceKeyChange(null)
                            onShowWorkspaceDetails(Triple(name, description, localWorkspacePath))
                        }
                    } else null
                )
                .heightIn(min = 48.dp)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xxs),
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
                DsRollingText(
                    text = stringResource(R.string.chat_history_drawer_conversation_count, chatCount),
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
    }
    AnimatedVisibility(
        visible = isOpenGroup,
        enter = AppMotion.Transitions.expand(reducedMotion),
        exit = AppMotion.Transitions.collapse(reducedMotion),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
            groupTree.forEachIndexed { idx, item ->
                val last = !hasMore && idx == groupTree.lastIndex
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.sm)
                        .padding(top = if (idx == 0) 4.dp else 1.dp, bottom = if (last) 6.dp else 0.dp)
                ) {
                    historyRow(item)
                }
            }
            if (hasMore) {
                val moreInteraction = remember { MutableInteractionSource() }
                val morePressed by moreInteraction.collectIsPressedAsState()
                val moreBg by animateColorAsState(
                    targetValue = if (morePressed) colors.onSurface.copy(alpha = 0.045f).compositeOver(card) else Color.Transparent,
                    animationSpec = AppMotion.Springs.gentle(reducedMotion),
                    label = "ws_more_press_tint",
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(moreBg)
                        .clickable(
                            interactionSource = moreInteraction,
                            indication = null,
                            onClick = { onOpenWorkspaceHistory(groupName, name) }
                        )
                        .heightIn(min = 40.dp)
                        .padding(horizontal = AgclioDesign.spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.chat_history_drawer_view_all, chatCount),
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
    if (firstRimHeight > 0.5.dp && rimAlpha > 0.02f) {
        val rim1Shape = RoundedCornerShape(
            bottomStart = (AgclioDesign.radii.cardGroup - 2.dp).coerceAtLeast(4.dp),
            bottomEnd = (AgclioDesign.radii.cardGroup - 2.dp).coerceAtLeast(4.dp),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp)
                .height(firstRimHeight)
                .graphicsLayer { alpha = rimAlpha }
                .clip(rim1Shape)
                .background(colors.surfaceContainerHigh.copy(alpha = 0.78f))
                .border(
                    width = AgclioDesign.borders.hairline,
                    color = colors.outlineVariant.copy(alpha = 0.42f),
                    shape = rim1Shape,
                )
        )
    }
    if (secondRimHeight > 0.5.dp && rimAlpha > 0.02f) {
        val rim2Shape = RoundedCornerShape(
            bottomStart = (AgclioDesign.radii.cardGroup - 4.dp).coerceAtLeast(3.dp),
            bottomEnd = (AgclioDesign.radii.cardGroup - 4.dp).coerceAtLeast(3.dp),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .height(secondRimHeight)
                .graphicsLayer { alpha = rimAlpha * 0.85f }
                .clip(rim2Shape)
                .background(colors.surfaceContainerHighest.copy(alpha = 0.56f))
                .border(
                    width = AgclioDesign.borders.hairline,
                    color = colors.outlineVariant.copy(alpha = 0.28f),
                    shape = rim2Shape,
                )
        )
    }
    }
}

// Underdamped springs can overshoot both endpoints; Compose rejects negative radii.
internal fun boundedWorkspaceCardCorner(radius: Dp, maximum: Dp): Dp =
    radius.coerceIn(0.dp, maximum)
