package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isJellyPopupMotionEnabled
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
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsJellySearchBarHost
import ai.antigem.ui.designsystem.DsSearchField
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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.key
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
import ai.antigem.ui.designsystem.DsSpacedColumn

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
    val collapsedRow: @Composable () -> Unit = {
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
    if (isJellyPopupMotionEnabled()) {
        val showSearch = searchActive && isOpen
        DsJellySearchBarHost(
            expanded = showSearch,
            modifier = modifier,
            triggerOnEnd = true,
            actionSlotSize = AgclioDesign.sizes.topBarCircleButton,
            gap = 8.dp,
            collapsedContent = collapsedRow,
            expandedField = { fieldModifier ->
                LaunchedEffect(showSearch) {
                    if (showSearch) {
                        searchFocusRequester.requestFocus()
                        onRequestKeyboardShow()
                    }
                }
                HistorySearch(
                    searchQuery,
                    onQueryChange = onSearchQueryChange,
                    hint = stringResource(R.string.browser_screen_search),
                    modifier = fieldModifier
                        .focusRequester(searchFocusRequester)
                        .onFocusChanged { onSearchFocusChange(it.hasFocus) },
                    onSearch = onSubmitSearch,
                    enabled = showSearch,
                )
            },
            expandedAction = {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    containerColor = card,
                    separatedSurface = true,
                    contentColor = colors.onSurface,
                    onClick = onClearSearch,
                )
            },
        )
        return
    }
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
            collapsedRow()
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
    val entries = buildList {
        add(Triple(DsRoundedIcons.FolderOpen, stringResource(R.string.agy_cloud_ui_projects), false) to onProjects)
        if (paseoEnabled) {
            add(Triple(DsRoundedIcons.Branch, stringResource(R.string.chat_history_drawer_team), teamsOnly) to onToggleTeams)
        }
        add(Triple(DsRoundedIcons.Terminal, stringResource(R.string.settings_section_terminal_title), false) to onTerminal)
        onFiles?.let {
            add(Triple(DsRoundedIcons.Folder, stringResource(R.string.chat_history_drawer_files), false) to it)
        }
        onOpenUnifiedHistory?.let {
            add(Triple(DsRoundedIcons.History, stringResource(R.string.thread_history_title), false) to it)
        }
    }
    DsGroupedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 10.dp)
    ) {
        entries.forEachIndexed { index, (meta, action) ->
            val (icon, label, selected) = meta
            if (index > 0) {
                DsInsetDivider(startIndent = 48.dp)
            }
            DrawerShortcutRow(
                icon = icon,
                label = label,
                selected = selected,
                onClick = action
            )
        }
    }
}

@Composable
private fun HistorySearch(
    query: String,
    onQueryChange: (String) -> Unit,
    hint: String,
    modifier: Modifier,
    onSearch: () -> Unit,
    enabled: Boolean = true,
) {
    DsSearchField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = hint,
        clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
        modifier = modifier,
        enabled = enabled,
        onSearch = onSearch,
        floating = true,
    )
}

@Composable
private fun DrawerShortcutRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pressScaleFeedback(interactionSource)
            .background(if (selected) dsSoftSelectedFill() else Color.Transparent)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick
            )
            .heightIn(min = 44.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = label,
            style = AgclioDesign.typography.rowTitle,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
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
    DsSpacedColumn(
        Modifier.fillMaxWidth().background(stickyScrim).padding(top = 0.dp, bottom = 2.dp),
        verticalSpacing = 2.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp),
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
                    title = if (hasQuery && targetArchived) stringResource(R.string.chat_search_no_archived_result, searchQuery.toString())
                        else if (hasQuery) stringResource(R.string.chat_history_drawer_no_chats_found_matching, "", searchQuery.toString())
                        else if (targetArchived) stringResource(R.string.chat_history_drawer_no_archived_chats_archive_a_chat_from)
                        else stringResource(R.string.chat_history_drawer_no_recent_chats)
                )
            }
            else -> Unit
        }
    }
}
