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
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsPillSearchField
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

@Composable
internal fun ChatHistoryDrawerTopBar(
    isOpen: Boolean,
    searchActive: Boolean,
    searchQuery: String,
    searchFocusRequester: FocusRequester,
    card: Color,
    colors: ColorScheme,
    onSearchQueryChange: (String) -> Unit,
    onSearchFocusChange: (Boolean) -> Unit,
    onSubmitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onOpenSearch: () -> Unit,
    onAccounts: () -> Unit,
    onClose: () -> Unit,
    onRequestKeyboardShow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val reducedMotion = AgclioDesign.reducedMotion
    AnimatedContent(
        targetState = searchActive && isOpen,
        modifier = modifier.fillMaxWidth(),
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
                Spacer(Modifier.weight(1f))
                DsTopBarActionCapsule(
                    actions = listOf(
                        DsTopBarCapsuleAction(
                            icon = DsRoundedIcons.Search,
                            contentDescription = stringResource(R.string.browser_screen_search),
                            tint = if (searchQuery.isNotBlank()) colors.primary else colors.onSurface,
                            onClick = onOpenSearch,
                        ),
                        DsTopBarCapsuleAction(
                            icon = DsRoundedIcons.SidebarCollapsed,
                            contentDescription = stringResource(R.string.chat_history_drawer_back_to_conversation),
                            tint = colors.onSurface,
                            onClick = onClose,
                        ),
                    ),
                    height = AgclioDesign.sizes.topBarCircleButton,
                    containerColor = dsMaterialCardColor(card),
                    backdropBase = card,
                )
            }
        }
    }
}

@Composable
internal fun ChatHistoryDrawerShortcuts(
    paseoEnabled: Boolean,
    teamsOnly: Boolean,
    onProjects: () -> Unit,
    onToggleTeams: () -> Unit,
    onTerminal: () -> Unit,
    onFiles: (() -> Unit)?,
    onOpenUnifiedHistory: (() -> Unit)?
) {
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
            val reducedMotion = AgclioDesign.reducedMotion
            val headerTitle = if (teamsOnly) {
                selectedTeam?.root?.title ?: stringResource(R.string.chat_history_drawer_team)
            } else {
                workspaceHistory?.second ?: stringResource(
                    if (showArchived) R.string.chat_history_drawer_archived_title
                    else R.string.chat_history_drawer_history_title
                )
            }
            AnimatedContent(
                targetState = headerTitle to showArchived,
                transitionSpec = {
                    val direction = if (targetState.second != initialState.second) {
                        if (targetState.second) 1 else -1
                    } else 1
                    AppMotion.Transitions.tickerSlide(
                        horizontal = false,
                        direction = direction,
                        reducedMotion = reducedMotion
                    ) using SizeTransform(clip = false)
                },
                contentAlignment = Alignment.CenterStart,
                modifier = Modifier.weight(1f),
                label = "drawer_header_title"
            ) { (title, _) ->
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!teamsOnly && !searching && !groupByWorkspace && expandedParentIds.isNotEmpty()) {
                DsIconButton(DsRoundedIcons.Up, stringResource(R.string.chat_history_drawer_collapse_all), onClick = onCollapseAllParents)
            }
            if (!teamsOnly) {
                DrawerArchiveToggleButton(
                    showArchived = showArchived,
                    colors = colors,
                    onClick = onToggleShowArchived
                )
            }
        }
        DsExpandableContent(expanded = !teamsOnly) {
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
        DsExpandableContent(expanded = !teamsOnly && groupByWorkspace && (grouped.isNotEmpty() || workspaceHistory != null)) {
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

@Composable
private fun DrawerArchiveToggleButton(
    showArchived: Boolean,
    colors: ColorScheme,
    onClick: () -> Unit
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val interactionSource = remember { MutableInteractionSource() }
    val label = stringResource(
        if (showArchived) R.string.chat_history_drawer_back_to_chats
        else R.string.chat_history_drawer_archive_short
    )
    val containerColor by animateColorAsState(
        targetValue = if (showArchived) dsSoftSelectedFill() else Color.Transparent,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "drawer_archive_btn_bg"
    )
    val iconTint by animateColorAsState(
        targetValue = if (showArchived) colors.onSurface else colors.onSurfaceVariant,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "drawer_archive_btn_tint"
    )
    Box(
        modifier = Modifier
            .size(AgclioDesign.sizes.touchTarget)
            .pressScaleFeedback(interactionSource)
            .clip(CircleShape)
            .background(containerColor)
            .semantics { contentDescription = label }
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        AnimatedContent(
            targetState = showArchived,
            transitionSpec = { AppMotion.Transitions.capsuleContent(reducedMotion) },
            contentAlignment = Alignment.Center,
            label = "drawer_archive_btn_icon"
        ) { archived ->
            Icon(
                imageVector = if (archived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(AgclioDesign.iconSizes.lg)
            )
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
            Box(dsObjectItemMotion().fillMaxWidth()) {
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
        }
    } else if (selectedTeam != null) {
        item("team-summary") {
            Text(
                stringResource(R.string.agclio_team_member_count, selectedTeam.members.size),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = dsObjectItemMotion().padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
        items(selectedTeam.members, key = { "team-member:${it.conversation.id}" }) { member ->
            val agent = member.conversation
            Box(dsObjectItemMotion().fillMaxWidth()) {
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
        }
    } else {
        val visibleTeams = teams.filter { team ->
            searchQuery.isBlank() || team.members.any { it.conversation.title.contains(searchQuery, ignoreCase = true) }
        }
        if (visibleTeams.isEmpty()) {
            item("team-empty") {
                Box(dsObjectItemMotion().fillMaxWidth()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Branch,
                        title = stringResource(if (teams.isEmpty()) R.string.agclio_team_empty else R.string.agclio_team_no_match),
                        subtitle = if (teams.isEmpty()) stringResource(R.string.agclio_team_empty_hint) else null,
                        actionLabel = if (teams.isEmpty()) stringResource(R.string.agclio_team_new_chat) else null,
                        onAction = if (teams.isEmpty()) onNewTeamChat else null
                    )
                }
            }
        }
        items(visibleTeams, key = { "team-root:${it.root.id}" }) { team ->
            Box(dsObjectItemMotion().fillMaxWidth()) {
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
}

@Composable
internal fun ChatHistoryDrawerStatusView(
    state: String,
    searchQuery: String,
    showArchived: Boolean,
    errorMessage: String? = null,
    onRetry: (() -> Unit)? = null
) {
    DsMorphingContent(
        targetState = Triple(state, showArchived, searchQuery.isNotBlank()),
        modifier = Modifier.fillMaxWidth(),
        label = "drawer_status_view"
    ) { (targetState, targetArchived, hasQuery) ->
        when (targetState) {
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
                    icon = if (targetArchived && !hasQuery) DsRoundedIcons.Archive else DsIconKind.Chat.vector,
                    title = if (hasQuery) stringResource(R.string.chat_history_drawer_no_chats_found_matching, (if (targetArchived) "archived " else "").toString(), searchQuery.toString())
                        else if (targetArchived) stringResource(R.string.chat_history_drawer_no_archived_chats_archive_a_chat_from)
                        else stringResource(R.string.chat_history_drawer_no_recent_chats)
                )
            }
            else -> Unit
        }
    }
}

internal fun LazyListScope.chatHistoryWorkspaceGroupsSection(
    grouped: Map<String, List<Conversation>>,
    openGroups: Set<String>,
    searching: Boolean,
    showArchived: Boolean,
    selectedRootId: String?,
    groupLabels: Map<String, String>,
    duplicateLabels: Set<String>,
    subagentsByParent: Map<String, List<Conversation>>,
    visibleExpandedParents: Set<String>,
    onToggleGroupOpen: (String, Boolean) -> Unit,
    onShowWorkspaceDetails: (Triple<String, String, String?>) -> Unit,
    onArchiveWorkspace: ((List<String>, Boolean, String) -> Unit)?,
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
        val archivableIds = chats.filter { !it.readOnly }.map { it.id }

        val groupTree =
            buildVisibleChatTree(displayChats, subagentsByParent, visibleExpandedParents)
        item(key = "hdr_$groupName") {
            WorkspaceGroupHeader(
                groupName = groupName,
                label = label,
                description = description,
                disambiguation = disambiguation,
                chatCount = chats.size,
                archivableIds = archivableIds,
                isOpenGroup = isOpenGroup,
                searching = searching,
                showArchived = showArchived,
                onToggleGroupOpen = { onToggleGroupOpen(groupName, isOpenGroup) },
                onShowWorkspaceDetails = onShowWorkspaceDetails,
                onArchiveWorkspace = onArchiveWorkspace,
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

/** Smooth C1-continuous rubber-band resistance past either horizontal swipe commit threshold. */
private fun applyWorkspaceSwipeDamping(rawDragPx: Float, thresholdPx: Float, maxExtraPx: Float): Float {
    if (rawDragPx == 0f) return 0f
    val sign = if (rawDragPx < 0f) -1f else 1f
    val absDrag = abs(rawDragPx)
    val dampedAbs = if (absDrag <= thresholdPx) {
        absDrag
    } else {
        val excess = absDrag - thresholdPx
        thresholdPx + (excess * maxExtraPx) / (excess + maxExtraPx)
    }
    return sign * dampedAbs
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LazyItemScope.WorkspaceGroupHeader(
    groupName: String,
    label: String,
    description: String,
    disambiguation: String?,
    chatCount: Int,
    archivableIds: List<String>,
    isOpenGroup: Boolean,
    searching: Boolean,
    showArchived: Boolean,
    onToggleGroupOpen: () -> Unit,
    onShowWorkspaceDetails: (Triple<String, String, String?>) -> Unit,
    onArchiveWorkspace: ((List<String>, Boolean, String) -> Unit)?,
    card: Color,
    colors: ColorScheme,
    groupTree: List<VisibleChatTreeItem>,
    hasMore: Boolean,
    onOpenWorkspaceHistory: (String, String) -> Unit,
    historyRow: @Composable (VisibleChatTreeItem) -> Unit
) {
    val archiveActionLabel = stringResource(
        if (showArchived) R.string.chat_history_drawer_unarchive_short
        else R.string.chat_history_drawer_archive_short
    )
    val openAllActionLabel = stringResource(R.string.chat_history_drawer_view_all_short)
    val name = when (groupName) {
        PINNED_GROUP -> stringResource(R.string.upgrade_201_chat_pinned)
        NO_WORKSPACE_GROUP -> stringResource(R.string.chat_history_drawer_no_workspace)
        else -> label
    }
    val localWorkspacePath = if (groupName.startsWith("path:")) {
        groupName.removePrefix("path:").takeIf { it.isNotBlank() }
    } else null
    val canSwipeArchive = !searching && onArchiveWorkspace != null && archivableIds.isNotEmpty()
    val canSwipeOpenHistory = !searching && chatCount > 0
    val canSwipeAny = canSwipeArchive || canSwipeOpenHistory
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = AgclioDesign.reducedMotion
    val commitThresholdPx = with(density) { 78.dp.toPx() }
    val maxExtraDragPx = with(density) { 52.dp.toPx() }
    val systemEdgeGuardPx = with(density) { 24.dp.toPx() }
    var headerWidthPx by remember(showArchived, groupName) { mutableIntStateOf(0) }
    var rawDragPx by remember(showArchived, groupName) { mutableFloatStateOf(0f) }
    var isDragging by remember(showArchived, groupName) { mutableStateOf(false) }
    var dragDirection by remember(showArchived, groupName) { mutableIntStateOf(0) } // -1 archive, +1 open all
    var armed by remember(showArchived, groupName) { mutableStateOf(false) }
    var committed by remember(showArchived, groupName) { mutableStateOf(false) }
    val latestArchivableIds by rememberUpdatedState(archivableIds)
    val latestShowArchived by rememberUpdatedState(showArchived)
    val latestName by rememberUpdatedState(name)
    val latestOnArchiveWorkspace by rememberUpdatedState(onArchiveWorkspace)
    val latestOnOpenWorkspaceHistory by rememberUpdatedState(onOpenWorkspaceHistory)
    val latestCanSwipeArchive by rememberUpdatedState(canSwipeArchive)
    val latestCanSwipeOpenHistory by rememberUpdatedState(canSwipeOpenHistory)

    LaunchedEffect(canSwipeAny) {
        if (!canSwipeAny && !committed) {
            isDragging = false
            dragDirection = 0
            rawDragPx = 0f
            armed = false
        }
    }

    LaunchedEffect(showArchived, groupName, committed) {
        if (!committed) return@LaunchedEffect
        val targetIds = latestArchivableIds
        val targetArchived = !latestShowArchived
        val targetName = latestName
        val exitDelayMs = AppMotion.Durations.resolve(AppMotion.Durations.FAST, reducedMotion).toLong()
        if (exitDelayMs > 0L) delay(exitDelayMs)
        latestOnArchiveWorkspace?.invoke(targetIds, targetArchived, targetName)
        // Safety reset in case the workspace stays composed after archiving.
        delay(450L)
        committed = false
        dragDirection = 0
        rawDragPx = 0f
        armed = false
    }

    val targetOffsetPx = when {
        committed -> -(headerWidthPx.takeIf { it > 0 }?.toFloat() ?: (commitThresholdPx * 3f))
        isDragging -> applyWorkspaceSwipeDamping(rawDragPx, commitThresholdPx, maxExtraDragPx)
        else -> 0f
    }
    val animatedOffsetPxState = animateFloatAsState(
        targetValue = targetOffsetPx,
        animationSpec = AppMotion.Springs.snappy(isDragging || reducedMotion),
        label = "ws_swipe_offset"
    )
    val showArchiveBackdrop by remember(showArchived, groupName) { computedStateOf { animatedOffsetPxState.value < -2f || committed } }
    val showOpenAllBackdrop by remember(showArchived, groupName) { computedStateOf { animatedOffsetPxState.value > 2f && !committed } }
    val commitAlpha by animateFloatAsState(
        targetValue = if (committed) 0f else 1f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "ws_archive_commit_alpha"
    )
    // Monochrome UI-standard swipe fills:
    // - Open all (primary forward) & Unarchive (restore): high-contrast primary / onPrimary
    // - Archive (reversible secondary): restrained graphite neutral distinct from pure ink primary
    val isDark = colors.background.luminance() < 0.5f
    val archiveBloomColor = if (showArchived) {
        colors.primary
    } else if (isDark) {
        lerp(colors.surfaceVariant, colors.onSurface, 0.18f)
    } else {
        lerp(colors.surfaceVariant, colors.onSurface, 0.68f)
    }
    val archiveArmedFgColor = if (showArchived) {
        colors.onPrimary
    } else if (isDark) {
        colors.onSurface
    } else {
        colors.surface
    }
    val openAllBloomColor = colors.primary
    val openAllArmedFgColor = colors.onPrimary

    val archiveArmed = (armed && dragDirection == -1) || committed
    val openAllArmed = armed && dragDirection == 1 && !committed
    val archiveBloomProgress by animateFloatAsState(
        targetValue = if (archiveArmed) 1f else 0f,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_archive_bloom"
    )
    val openAllBloomProgress by animateFloatAsState(
        targetValue = if (openAllArmed) 1f else 0f,
        animationSpec = AppMotion.Springs.gentle(reducedMotion),
        label = "ws_open_all_bloom"
    )
    val archiveForegroundColor by animateColorAsState(
        targetValue = if (archiveArmed) archiveArmedFgColor else colors.onSurfaceVariant,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "ws_archive_fg"
    )
    val openAllForegroundColor by animateColorAsState(
        targetValue = if (openAllArmed) openAllArmedFgColor else colors.onSurfaceVariant,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "ws_open_all_fg"
    )
    val archiveIconScale by animateFloatAsState(
        targetValue = if (archiveArmed) 1.15f else 1f,
        animationSpec = AppMotion.Springs.chatPullBadge(reducedMotion),
        label = "ws_archive_icon_scale"
    )
    val archiveIconTilt by animateFloatAsState(
        targetValue = if (archiveArmed) -8f else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "ws_archive_icon_tilt"
    )
    val openAllIconScale by animateFloatAsState(
        targetValue = if (openAllArmed) 1.15f else 1f,
        animationSpec = AppMotion.Springs.chatPullBadge(reducedMotion),
        label = "ws_open_all_icon_scale"
    )
    val openAllIconShiftPx by animateFloatAsState(
        targetValue = if (openAllArmed) with(density) { 3.dp.toPx() } else 0f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "ws_open_all_icon_shift"
    )
    val rimCount = when {
        chatCount >= 3 -> 2
        chatCount == 2 -> 1
        else -> 0
    }
    val cardCorner = boundedWorkspaceCardCorner(AgclioDesign.radii.cardGroup, AgclioDesign.radii.cardGroup)
    val headerInteraction = remember { MutableInteractionSource() }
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
            .padding(top = 6.dp)
            .graphicsLayer { alpha = commitAlpha },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(cardCorner))
            .background(card)
    ) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clipToBounds() // Keep both swipe blooms out of expanded history rows.
            .background(card)
            .onSizeChanged { headerWidthPx = it.width }
            .then(
                if (canSwipeAny) {
                    Modifier.semantics {
                        customActions = buildList {
                            if (canSwipeOpenHistory) {
                                add(
                                    CustomAccessibilityAction(openAllActionLabel) {
                                        if (!committed) {
                                            latestOnOpenWorkspaceHistory(groupName, latestName)
                                        }
                                        true
                                    }
                                )
                            }
                            if (canSwipeArchive) {
                                add(
                                    CustomAccessibilityAction(archiveActionLabel) {
                                        if (!committed) {
                                            committed = true
                                        }
                                        true
                                    }
                                )
                            }
                        }
                    }
                } else Modifier
            )
    ) {
        if (canSwipeArchive && showArchiveBackdrop) {
            val baseTrackColor = colors.surfaceVariant
            val pullFraction = ((-animatedOffsetPxState.value) / commitThresholdPx).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        drawRect(baseTrackColor)
                        if (archiveBloomProgress > 0.005f) {
                            val anchorX = (size.width - 42.dp.toPx()).coerceAtLeast(size.width * 0.5f)
                            val anchor = Offset(anchorX, size.height * 0.5f)
                            val maxRadius = hypot(size.width, size.height)
                            drawCircle(
                                color = archiveBloomColor,
                                radius = maxRadius * archiveBloomProgress,
                                center = anchor
                            )
                        }
                    }
                    .padding(horizontal = AgclioDesign.spacing.lg),
                contentAlignment = Alignment.CenterEnd
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    modifier = Modifier.graphicsLayer {
                        val baseScale = if (reducedMotion) 1f else 0.78f + 0.22f * pullFraction
                        val scale = baseScale * archiveIconScale
                        scaleX = scale
                        scaleY = scale
                        alpha = if (reducedMotion) 1f else (0.35f + 0.65f * pullFraction).coerceIn(0f, 1f)
                    }
                ) {
                    Icon(
                        imageVector = if (showArchived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                        contentDescription = null,
                        tint = archiveForegroundColor,
                        modifier = Modifier
                            .size(AgclioDesign.iconSizes.lg)
                            .graphicsLayer {
                                rotationZ = if (reducedMotion) 0f else archiveIconTilt
                            }
                    )
                    Text(
                        text = archiveActionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = archiveForegroundColor,
                        maxLines = 1
                    )
                }
            }
        }
        if (canSwipeOpenHistory && showOpenAllBackdrop) {
            val baseTrackColor = colors.surfaceVariant
            val pullFraction = (animatedOffsetPxState.value / commitThresholdPx).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        drawRect(baseTrackColor)
                        if (openAllBloomProgress > 0.005f) {
                            val anchorX = 42.dp.toPx().coerceAtMost(size.width * 0.5f)
                            val anchor = Offset(anchorX, size.height * 0.5f)
                            val maxRadius = hypot(size.width, size.height)
                            drawCircle(
                                color = openAllBloomColor,
                                radius = maxRadius * openAllBloomProgress,
                                center = anchor
                            )
                        }
                    }
                    .padding(horizontal = AgclioDesign.spacing.lg),
                contentAlignment = Alignment.CenterStart
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    modifier = Modifier.graphicsLayer {
                        val baseScale = if (reducedMotion) 1f else 0.78f + 0.22f * pullFraction
                        val scale = baseScale * openAllIconScale
                        scaleX = scale
                        scaleY = scale
                        alpha = if (reducedMotion) 1f else (0.35f + 0.65f * pullFraction).coerceIn(0f, 1f)
                    }
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Forward,
                        contentDescription = null,
                        tint = openAllForegroundColor,
                        modifier = Modifier
                            .size(AgclioDesign.iconSizes.lg)
                            .graphicsLayer {
                                translationX = if (reducedMotion) 0f else openAllIconShiftPx
                            }
                    )
                    Text(
                        text = openAllActionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = openAllForegroundColor,
                        maxLines = 1
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(animatedOffsetPxState.value.roundToInt(), 0) }
                .background(card)
                .then(
                    if (canSwipeAny) {
                        Modifier.pointerInput(showArchived, groupName, commitThresholdPx, systemEdgeGuardPx) {
                            var startedInSystemEdge = false
                            try {
                                detectHorizontalDragGestures(
                                    onDragStart = { startOffset ->
                                        if (!committed) {
                                            startedInSystemEdge = startOffset.x < systemEdgeGuardPx
                                            isDragging = true
                                            dragDirection = 0
                                            rawDragPx = 0f
                                            armed = false
                                        }
                                    },
                                    onHorizontalDrag = { change, dragAmount ->
                                        if (committed) return@detectHorizontalDragGestures
                                        if (dragDirection == 0 && dragAmount != 0f) {
                                            dragDirection = when {
                                                dragAmount < 0f && latestCanSwipeArchive -> -1
                                                dragAmount > 0f && latestCanSwipeOpenHistory && !startedInSystemEdge -> 1
                                                else -> 0
                                            }
                                        }
                                        when (dragDirection) {
                                            -1 -> {
                                                change.consume()
                                                rawDragPx = (rawDragPx + dragAmount).coerceAtMost(0f)
                                                val nowArmed = -rawDragPx >= commitThresholdPx
                                                if (nowArmed != armed) {
                                                    armed = nowArmed
                                                    haptic.performHapticFeedback(
                                                        if (nowArmed) HapticFeedbackType.LongPress
                                                        else HapticFeedbackType.TextHandleMove
                                                    )
                                                }
                                            }
                                            1 -> {
                                                change.consume()
                                                rawDragPx = (rawDragPx + dragAmount).coerceAtLeast(0f)
                                                val nowArmed = rawDragPx >= commitThresholdPx
                                                if (nowArmed != armed) {
                                                    armed = nowArmed
                                                    haptic.performHapticFeedback(
                                                        if (nowArmed) HapticFeedbackType.LongPress
                                                        else HapticFeedbackType.TextHandleMove
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    onDragEnd = {
                                        if (committed) return@detectHorizontalDragGestures
                                        val dir = dragDirection
                                        val wasArmed = armed
                                        isDragging = false
                                        if (dir == -1 && wasArmed) {
                                            committed = true
                                        } else {
                                            rawDragPx = 0f
                                            armed = false
                                            dragDirection = 0
                                            if (dir == 1 && wasArmed) {
                                                latestOnOpenWorkspaceHistory(groupName, latestName)
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        if (!committed) {
                                            isDragging = false
                                            dragDirection = 0
                                            rawDragPx = 0f
                                            armed = false
                                        }
                                    }
                                )
                            } finally {
                                if (!committed) {
                                    isDragging = false
                                    dragDirection = 0
                                    rawDragPx = 0f
                                    armed = false
                                }
                            }
                        }
                    } else Modifier
                )
                .combinedClickable(
                    interactionSource = headerInteraction,
                    indication = LocalIndication.current,
                    enabled = !searching && !committed,
                    onClick = { onToggleGroupOpen() },
                    onLongClick = if (groupName != PINNED_GROUP && groupName != NO_WORKSPACE_GROUP) {
                        {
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = moreInteraction,
                            indication = LocalIndication.current,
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
