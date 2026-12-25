package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.isJellyPopupMotionEnabled
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsJellySearchBarHost
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsOverlayVisibility
import ai.antigem.ui.designsystem.dsDockCollapseLowerLayer
import ai.antigem.ui.designsystem.dsEdgeMaterial
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.Dp

/**
 * 1:1 symmetrical V5 drawer top bar:
 * - Left: 44dp Settings circle button (or Back when inside Teams / Archived sub-view)
 * - Center: Dead-center engine/mode title with pull-down workbench hint (tap toggles workbench)
 * - Right: 44dp Search circle button that morphs in-place via [DsJellySearchBarHost]
 */
@Composable
internal fun ChatHistoryV5TopBar(
    isOpen: Boolean,
    title: String,
    workbenchOpen: Boolean,
    showWorkbenchHint: Boolean,
    showBackLeading: Boolean,
    searchActive: Boolean,
    searchQuery: String,
    searchFocusRequester: FocusRequester,
    card: Color,
    colors: ColorScheme,
    onLeadingClick: () -> Unit,
    onToggleWorkbench: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSearchFocusChange: (Boolean) -> Unit,
    onSubmitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onOpenSearch: () -> Unit,
    onRequestKeyboardShow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val buttonSize = AgclioDesign.sizes.topBarCircleButton
    val workbenchActionLabel = stringResource(
        if (workbenchOpen) R.string.chat_history_drawer_collapse_workbench_hint
        else R.string.chat_history_drawer_pull_workbench_hint,
    )
    val collapsedRow: @Composable () -> Unit = {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = buttonSize + 4.dp),
        ) {
            DsCircleIconButton(
                icon = if (showBackLeading) DsRoundedIcons.Back else DsRoundedIcons.Settings,
                contentDescription = stringResource(
                    if (showBackLeading) R.string.chat_history_drawer_back_to_chats
                    else R.string.chat_history_drawer_settings
                ),
                containerColor = card,
                separatedSurface = true,
                contentColor = colors.onSurface,
                onClick = onLeadingClick,
                modifier = Modifier.align(Alignment.CenterStart),
            )

            val titleInteraction = remember { MutableInteractionSource() }
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = buttonSize + 12.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .then(
                        if (showWorkbenchHint) {
                            Modifier
                                .pressScaleFeedback(titleInteraction, pressedScale = 0.96f)
                                .clickable(
                                    interactionSource = titleInteraction,
                                    indication = null,
                                    role = Role.Button,
                                    onClickLabel = workbenchActionLabel,
                                    onClick = onToggleWorkbench,
                                )
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 10.dp, vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                DsRollingText(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showWorkbenchHint) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = workbenchActionLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            imageVector = if (workbenchOpen) DsRoundedIcons.Up else DsRoundedIcons.Down,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant.copy(alpha = 0.72f),
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }

            DsCircleIconButton(
                icon = DsRoundedIcons.Search,
                contentDescription = stringResource(R.string.browser_screen_search),
                containerColor = card,
                separatedSurface = true,
                contentColor = if (searchQuery.isNotBlank()) colors.primary else colors.onSurface,
                onClick = onOpenSearch,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }

    if (isJellyPopupMotionEnabled()) {
        val showSearch = searchActive && isOpen
        DsJellySearchBarHost(
            expanded = showSearch,
            modifier = modifier,
            triggerOnEnd = true,
            actionSlotSize = buttonSize,
            gap = 8.dp,
            collapsedContent = collapsedRow,
            expandedField = { fieldModifier ->
                LaunchedEffect(showSearch) {
                    if (showSearch) {
                        searchFocusRequester.requestFocus()
                        onRequestKeyboardShow()
                    }
                }
                DsSearchField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    placeholder = stringResource(R.string.browser_screen_search),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = fieldModifier
                        .focusRequester(searchFocusRequester)
                        .onFocusChanged { onSearchFocusChange(it.hasFocus) },
                    enabled = showSearch,
                    onSearch = onSubmitSearch,
                    floating = true,
                )
            },
            expandedAction = {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.file_explorer_close_search),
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
                reducedMotion = reducedMotion,
            ) using SizeTransform(clip = false)
        },
        contentAlignment = Alignment.Center,
        label = "drawer_v5_search_bar_switch",
    ) { showSearch ->
        if (showSearch) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = buttonSize + 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DsSearchField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    placeholder = stringResource(R.string.browser_screen_search),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(searchFocusRequester)
                        .onFocusChanged { onSearchFocusChange(it.hasFocus) },
                    onSearch = onSubmitSearch,
                    floating = true,
                )
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.file_explorer_close_search),
                    containerColor = card,
                    separatedSurface = true,
                    contentColor = colors.onSurface,
                    onClick = onClearSearch,
                )
            }
            LaunchedEffect(Unit) {
                searchFocusRequester.requestFocus()
                onRequestKeyboardShow()
            }
        } else {
            collapsedRow()
        }
    }
}

private data class WorkbenchTileItem(
    val icon: ImageVector,
    val label: String,
    val selected: Boolean,
    val onClick: () -> Unit,
)

/** Pull-down M03 Workbench grid hidden by default to keep L1 zero-noise. */
@Composable
internal fun ChatHistoryV5WorkbenchCard(
    expanded: Boolean,
    paseoEnabled: Boolean,
    teamsOnly: Boolean,
    onProjects: () -> Unit,
    onTerminal: () -> Unit,
    onFiles: (() -> Unit)?,
    onToggleTeams: () -> Unit,
    onOpenUnifiedHistory: (() -> Unit)?,
    onOpenAgentTeamSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    DsExpandableContent(
        expanded = expanded,
        modifier = modifier.fillMaxWidth(),
    ) {
        val tiles = buildList {
            add(WorkbenchTileItem(DsRoundedIcons.FolderOpen, stringResource(R.string.agy_cloud_ui_projects), false, onProjects))
            add(WorkbenchTileItem(DsRoundedIcons.Terminal, stringResource(R.string.settings_section_terminal_title), false, onTerminal))
            onFiles?.let {
                add(WorkbenchTileItem(DsRoundedIcons.Folder, stringResource(R.string.chat_history_drawer_files), false, it))
            }
            if (paseoEnabled) {
                add(WorkbenchTileItem(DsRoundedIcons.Branch, stringResource(R.string.chat_history_drawer_team), teamsOnly, onToggleTeams))
            }
            onOpenUnifiedHistory?.let {
                add(WorkbenchTileItem(DsRoundedIcons.History, stringResource(R.string.thread_history_title), false, it))
            }
            onOpenAgentTeamSettings?.let {
                add(WorkbenchTileItem(DsRoundedIcons.Hub, stringResource(R.string.drawer_workbench_roles), false, it))
            }
        }
        val rows = tiles.chunked(3)
        val colors = MaterialTheme.colorScheme
        val tileBg = if (isAppInDarkTheme()) {
            colors.surfaceContainerHighest.copy(alpha = 0.72f)
        } else {
            colors.surfaceContainerLow
        }
        DsGroupedCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            rows.forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowItems.forEach { item ->
                        val interaction = remember { MutableInteractionSource() }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .pressScaleFeedback(interaction, pressedScale = 0.95f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (item.selected) dsSoftSelectedFill() else tileBg)
                                .clickable(
                                    interactionSource = interaction,
                                    indication = LocalIndication.current,
                                    role = Role.Button,
                                    onClick = item.onClick,
                                )
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = null,
                                tint = if (item.selected) colors.primary else colors.onSurface,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (item.selected) colors.primary else colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat(3 - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

private enum class ChatHistoryDrawerModeTab {
    RECENT,
    PROJECTS,
    ARCHIVED,
}

/**
 * Lightweight single secondary entry for Dot Pure Chat inside the left drawer.
 * Keeps Dot strictly secondary to the main dev workspace with zero multi-thread inbox clutter.
 */
@Composable
internal fun ChatHistoryV5DotEntryCard(
    colors: ColorScheme,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val interaction = remember { MutableInteractionSource() }
    val chipBg = colors.primary.copy(alpha = if (isDark) 0.14f else 0.08f)
    DsGroupedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .pressScaleFeedback(interaction, pressedScale = 0.985f),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(chipBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Chat,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = stringResource(R.string.drawer_dot_entry_title),
                    style = AgclioDesign.typography.rowTitle,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.drawer_dot_entry_subtitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = colors.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** Smooth draggable 3-segment capsule unifying Recent Threads, Projects, and Archived. */
@Composable
internal fun ChatHistoryV5ModeBar(
    showProjects: Boolean,
    showArchived: Boolean,
    onSelectProjects: (Boolean) -> Unit,
    onToggleArchived: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedTab = when {
        showArchived -> ChatHistoryDrawerModeTab.ARCHIVED
        showProjects -> ChatHistoryDrawerModeTab.PROJECTS
        else -> ChatHistoryDrawerModeTab.RECENT
    }
    val recentLabel = stringResource(R.string.chat_history_drawer_tab_recent)
    val projectsLabel = stringResource(R.string.chat_history_drawer_tab_projects)
    val archiveLabel = stringResource(R.string.chat_history_drawer_archive_short)
    val options = remember(recentLabel, projectsLabel, archiveLabel) {
        listOf(
            DsSegmentOption(ChatHistoryDrawerModeTab.RECENT, recentLabel),
            DsSegmentOption(ChatHistoryDrawerModeTab.PROJECTS, projectsLabel),
            DsSegmentOption(ChatHistoryDrawerModeTab.ARCHIVED, archiveLabel),
        )
    }
    DsSlidingSelector(
        options = options,
        selected = selectedTab,
        onSelect = { target ->
            when (target) {
                ChatHistoryDrawerModeTab.RECENT -> {
                    if (showArchived) onToggleArchived()
                    onSelectProjects(false)
                }
                ChatHistoryDrawerModeTab.PROJECTS -> {
                    if (showArchived) onToggleArchived()
                    onSelectProjects(true)
                }
                ChatHistoryDrawerModeTab.ARCHIVED -> {
                    onSelectProjects(false)
                    if (!showArchived) onToggleArchived()
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
        equalWidth = true,
        size = DsSlidingSelectorSize.Compact,
        textStyle = MaterialTheme.typography.labelLarge,
        dragToSelect = true,
    )
}

/** Top progressive blur + V5 top bar + bottom scrim + floating engine pill and new-chat button. */
@Composable
internal fun BoxScope.ChatHistoryDrawerChromeOverlays(
    drawerVisible: Boolean,
    topBarVisible: Boolean,
    topEdgeHeight: Dp,
    bottomEdgeHeight: Dp,
    statusBarTop: Dp,
    bottomControlInsets: Modifier,
    drawerDockCollapseProgress: () -> Float,
    reducedMotion: Boolean,
    canvas: Color,
    card: Color,
    colors: ColorScheme,
    topTitle: String,
    workbenchOpen: Boolean,
    teamsOnly: Boolean,
    showArchived: Boolean,
    searchActive: Boolean,
    searchQuery: String,
    searchFocusRequester: FocusRequester,
    filterAgents: List<HistoryDrawerAgentFilter?>,
    agentFilter: HistoryDrawerAgentFilter?,
    conversationCounts: Map<HistoryDrawerAgentFilter?, Int>,
    onLeadingClick: () -> Unit,
    onToggleWorkbench: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSearchFocusChange: (Boolean) -> Unit,
    onSubmitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onOpenSearch: () -> Unit,
    onRequestKeyboardShow: () -> Unit,
    onSelectAgent: (HistoryDrawerAgentFilter?) -> Unit,
    onNewChat: () -> Unit,
) {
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
            showWorkbenchHint = !teamsOnly && !searchActive,
            showBackLeading = teamsOnly || showArchived,
            searchActive = searchActive,
            searchQuery = searchQuery,
            searchFocusRequester = searchFocusRequester,
            card = card,
            colors = colors,
            onLeadingClick = onLeadingClick,
            onToggleWorkbench = onToggleWorkbench,
            onSearchQueryChange = onSearchQueryChange,
            onSearchFocusChange = onSearchFocusChange,
            onSubmitSearch = onSubmitSearch,
            onClearSearch = onClearSearch,
            onOpenSearch = onOpenSearch,
            onRequestKeyboardShow = onRequestKeyboardShow,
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
            onSelectAgent = onSelectAgent,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .then(bottomControlInsets)
                .padding(start = 16.dp, bottom = 10.dp)
                .dsDockCollapseLowerLayer(
                    progress = drawerDockCollapseProgress,
                    slideDistanceDp = 64.dp
                )
        )
    }

    ChatHistoryV5NewChatButton(
        card = card,
        colors = colors,
        dockProgress = drawerDockCollapseProgress,
        onNewChat = onNewChat,
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .then(bottomControlInsets)
            .padding(end = 16.dp, bottom = 10.dp),
    )
}
