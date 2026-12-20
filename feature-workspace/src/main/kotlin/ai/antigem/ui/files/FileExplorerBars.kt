package ai.antigem.ui.files

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import ai.antigem.theme.dsCollapseRebound
import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isJellyPopupMotionEnabled
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private enum class FileTopBarMode { NORMAL, SELECTION, PICK_SELECTION, SEARCH }
private enum class FileMenuPage { MAIN, VIEW_OPTIONS }

@Composable
internal fun FileExplorerTopBarCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconModifier: Modifier = Modifier,
) {
    val buttonFill = dsMaterialCardColor(dsGroupedCardColor())
    val buttonBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    )
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(AgclioDesign.sizes.touchTarget)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        DsTopBarCapsuleSurface(
            color = buttonFill,
            border = buttonBorder,
            backdropBase = dsGroupedCardColor(),
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = iconModifier.size(AgclioDesign.iconSizes.md)
                )
            }
        }
    }
}

@Composable
private fun FileExplorerPathTitleCapsule(
    folderName: String,
    subtitle: String?,
    crumbs: List<Crumb>,
    currentPath: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelectPath: (String) -> Unit,
    onCopyPath: () -> Unit,
    onOpenPlaces: () -> Unit,
    modifier: Modifier = Modifier,
    fillMaxWidth: Boolean = false,
    keepDialogSubtitle: Boolean = false,
) {
    val reduced = AgclioDesign.reducedMotion
    val buttonFill = dsMaterialCardColor(dsGroupedCardColor())
    val buttonBorder = dsFloatingControlBorder()
    val interaction = remember { MutableInteractionSource() }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = AppMotion.Springs.disclosureFloat(reduced),
        label = "file_explorer_path_chevron"
    )
    val triggerDescription = stringResource(R.string.explorer_components_places)
    val togglePathMenu = { onExpandedChange(!expanded) }
    val touchTarget = AgclioDesign.sizes.touchTarget
    Box(
        modifier = modifier,
        contentAlignment = if (fillMaxWidth) Alignment.CenterStart else Alignment.Center
    ) {
        DsTopBarCapsuleSurface(
            color = buttonFill,
            border = buttonBorder,
            backdropBase = dsGroupedCardColor(),
            modifier = Modifier
                .then(if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier)
                .heightIn(min = 40.dp)
                .dsCollapseRebound(expanded = expanded)
        ) {
            BoxWithConstraints {
                val showBreadcrumbs = crumbs.size > 1 && maxWidth >= touchTarget * 2
                if (showBreadcrumbs) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FileExplorerBreadcrumbs(
                                crumbs = crumbs,
                                currentPath = currentPath,
                                onSelectPath = { target ->
                                    onExpandedChange(false)
                                    onSelectPath(target)
                                },
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Box(
                                modifier = Modifier
                                    .size(touchTarget)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button, onClick = togglePathMenu)
                                    .semantics { contentDescription = triggerDescription },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Down,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = chevronRotation },
                                )
                            }
                        }
                        if (keepDialogSubtitle && !subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .then(if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                role = Role.Button,
                                onClick = togglePathMenu
                            )
                            .semantics {
                                heading()
                                contentDescription = "$folderName, $triggerDescription"
                            }
                            .padding(horizontal = AgclioDesign.spacing.md, vertical = 4.dp),
                        contentAlignment = if (fillMaxWidth) Alignment.CenterStart else Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = if (fillMaxWidth) Alignment.Start else Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = folderName,
                                    style = AgclioDesign.typography.pageTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Icon(
                                    imageVector = DsRoundedIcons.Down,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .graphicsLayer { rotationZ = chevronRotation }
                                )
                            }
                            if (!subtitle.isNullOrBlank()) {
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            maxMenuWidth = 300.dp,
            fitContent = false,
            belowAnchor = true
        ) {
            crumbs.forEachIndexed { index, crumb ->
                val isCurrent = index == crumbs.lastIndex
                DsActionItem(
                    text = {
                        Text(
                            text = crumb.label,
                            style = AgclioDesign.typography.rowTitle,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = crumb.icon ?: if (isCurrent) DsRoundedIcons.FolderOpen else DsRoundedIcons.Folder,
                            contentDescription = null,
                            tint = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    selected = isCurrent,
                    onClick = {
                        onExpandedChange(false)
                        if (!isCurrent && crumb.path != currentPath) {
                            onSelectPath(crumb.path)
                        }
                    }
                )
            }
            DsHairlineDivider()
            DsActionItem(
                text = {
                    Text(
                        text = stringResource(R.string.file_explorer_copy_folder_path),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = { Icon(DsRoundedIcons.Copy, null) },
                onClick = {
                    onExpandedChange(false)
                    onCopyPath()
                }
            )
            DsActionItem(
                text = {
                    Text(
                        text = stringResource(R.string.explorer_components_places),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = { Icon(DsRoundedIcons.SdCard, null) },
                trailingIcon = {
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                onClick = {
                    onExpandedChange(false)
                    onOpenPlaces()
                }
            )
        }
    }
}

@Composable
internal fun FileExplorerTopBar(
    state: FileExplorerState,
    title: String?,
    pickFilesLabel: String,
    visible: List<ExplorerEntry>,
    crumbs: List<Crumb>,
    folderName: String,
    isVisible: Boolean
) {
    val focusManager = LocalFocusManager.current
    val context = state.context
    val settings = state.settings

    // A fading search bar is still composed after close; only the active search can take input.
    fun updateSearchQuery(query: String) {
        if (!state.searching) return
        state.query = query
        state.invalidateSearch()
        if (state.deep) state.deepResults = null
    }

    fun selectSearchScope(deep: Boolean) {
        if (!state.searching) return
        state.invalidateSearch()
        state.deep = deep
        state.deepResults = null
        if (deep && state.query.isNotBlank()) state.startDeepSearch()
    }

    fun submitSearch() {
        if (!state.searching) return
        focusManager.clearFocus()
        if (state.query.isNotBlank()) {
            state.deep = true
            state.startDeepSearch()
        }
    }

    fun closeSearch() {
        if (!state.searching) return
        focusManager.clearFocus()
        state.closeSearch()
    }

    Box(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .matchParentSize()
                .dsTopEdgeMaterial(
                    base = MaterialTheme.colorScheme.background,
                    backdrop = isVisible
                )
        )
        val reducedMotion = AgclioDesign.reducedMotion
        val jellySearchMorph = isJellyPopupMotionEnabled()
        val topBarMode = when {
            state.selecting && state.onPickFiles != null -> FileTopBarMode.PICK_SELECTION
            state.selecting -> FileTopBarMode.SELECTION
            state.searching && !jellySearchMorph -> FileTopBarMode.SEARCH
            else -> FileTopBarMode.NORMAL
        }
        Column(Modifier.fillMaxWidth().statusBarsPadding().displayCutoutPadding().animateContentSize(AppMotion.Springs.snappy(reducedMotion))) {
            AnimatedContent(
                targetState = topBarMode,
                transitionSpec = {
                    if (targetState == FileTopBarMode.SEARCH || initialState == FileTopBarMode.SEARCH) {
                        AppMotion.Transitions.searchBarSwitch(
                            toSearch = targetState == FileTopBarMode.SEARCH,
                            reducedMotion = reducedMotion,
                        ) using SizeTransform(clip = false)
                    } else {
                        AppMotion.Transitions.capsuleContent(reducedMotion) using SizeTransform(clip = false)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = "file_explorer_top_bar_mode",
            ) { mode ->
                when (mode) {
                    FileTopBarMode.PICK_SELECTION -> {
                        val pickable = visible.filter { !it.isDir }
                        val files = state.selected.values.filter { !it.isDir }
                        PickSelectionBar(
                            count = files.size,
                            label = pickFilesLabel,
                            allSelected = files.size == pickable.size && pickable.isNotEmpty(),
                            onClear = { state.selected.clear() },
                            onSelectAll = { if (files.size == pickable.size) state.selected.clear() else pickable.forEach { state.selected[it.path] = it } },
                            onPick = { state.selected.clear(); state.onPickFiles?.invoke(files) }
                        )
                    }
                    FileTopBarMode.SELECTION -> SelectionBar(
                        count = state.selected.size,
                        allSelected = state.selected.size == visible.size && visible.isNotEmpty(),
                        scrolled = state.contentScrolled,
                        onClear = { state.selected.clear() },
                        onSelectAll = { if (state.selected.size == visible.size) state.selected.clear() else visible.forEach { state.selected[it.path] = it } }
                    )
                    FileTopBarMode.SEARCH -> SearchBar(
                        query = state.query,
                        folderName = folderName,
                        deep = state.deep,
                        active = state.searching,
                        onQuery = ::updateSearchQuery,
                        onBack = ::closeSearch,
                        onDeep = ::selectSearchScope,
                        onSubmit = ::submitSearch,
                    )
                    FileTopBarMode.NORMAL -> {
                        val normalContent: @Composable () -> Unit = {
                        Column(Modifier.fillMaxWidth()) {
                    var createMenuOpen by remember { mutableStateOf(false) }
                    var pathMenuOpen by remember { mutableStateOf(false) }
                    LaunchedEffect(state.isProjectsPage) {
                        if (state.isProjectsPage) pathMenuOpen = false
                    }
                    val openPlaces: () -> Unit = {
                        pathMenuOpen = false
                        state.placesOpen = true
                    }
                    val copyCurrentPath: () -> Unit = {
                        copyText(context, state.path)
                        state.snack(context.getString(R.string.workspace_file_path_copied))
                    }
                    val pathSubtitle = remember(crumbs, state.phoneTab, state.side) {
                        when {
                            crumbs.size > 1 -> crumbs.first().label
                            state.phoneTab -> if (state.side == ExplorerSide.PHONE) phoneTabName(context) else bridgeTabName(context)
                            else -> null
                        }
                    }
                    val searchDesc = stringResource(R.string.browser_screen_search)
                    val createDesc = stringResource(R.string.workspace_folder_browser_dialog_create)
                    val moreDesc = stringResource(R.string.text_selection_more)
                    val useCompactDialogBar = state.inDialog || title != null || !state.showFloatingBottomDock
                    // Selection and navigation replace this anchor. Keep the menu mounted until landing.
                    var afterOverflowClose by remember(state, state.side, state.path) {
                        mutableStateOf<(() -> Unit)?>(null)
                    }
                    fun closeThen(action: () -> Unit) {
                        afterOverflowClose = action
                        state.menuOpen = false
                    }
                    val overflowMenu: @Composable () -> Unit = {
                        DsAnchoredPopup(
                            expanded = state.menuOpen,
                            onDismissRequest = { state.menuOpen = false },
                            onClosed = {
                                val action = afterOverflowClose
                                afterOverflowClose = null
                                action?.invoke()
                            },
                            fitContent = true
                        ) {
                            val menuPage = if (state.viewOptionsOpen) FileMenuPage.VIEW_OPTIONS else FileMenuPage.MAIN
                            DsNestedPopupContent(
                                targetState = menuPage,
                                isForward = { _, to -> to == FileMenuPage.VIEW_OPTIONS }
                            ) { page ->
                                when (page) {
                                    FileMenuPage.VIEW_OPTIONS -> {
                                        DsPopupBackHeader(
                                            title = stringResource(R.string.file_explorer_sort_view),
                                            onBack = { state.viewOptionsOpen = false }
                                        )
                                        var remembered by remember { mutableIntStateOf(ExplorerPrefs.rememberedExtensions().size) }
                                        ViewOptionsContent(
                                            settings = settings,
                                            pickingFolder = state.pickingFolder,
                                            onChange = { ExplorerPrefs.update(it) },
                                            rememberedCount = remembered,
                                            onForgetChoices = { ExplorerPrefs.forgetChoices(); remembered = 0; state.snack(context.getString(R.string.workspace_file_open_with_cleared)) },
                                            showTitle = false
                                        )
                                    }
                                    FileMenuPage.MAIN -> {
                                        if (useCompactDialogBar) {
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.file_explorer_new_folder)) },
                                                leadingIcon = { Icon(DsRoundedIcons.FolderAdd, null) },
                                                onClick = { state.menuOpen = false; state.newIsDir = true }
                                            )
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.file_explorer_new_file)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Add, null) },
                                                onClick = { state.menuOpen = false; state.newIsDir = false }
                                            )
                                            if (state.onProjectCreated != null && state.side == ExplorerSide.BRIDGE) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.explorer_dialogs_project_from_template)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Rocket, null) },
                                                    onClick = { state.menuOpen = false; state.newProjectOpen = true }
                                                )
                                            }
                                            DsHairlineDivider()
                                        }
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.file_explorer_sort_view)) },
                                            leadingIcon = { Icon(DsRoundedIcons.Sort, null) },
                                            trailingIcon = { Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                                            onClick = { state.viewOptionsOpen = true },
                                            onDwell = { state.viewOptionsOpen = true }
                                        )
                                        DsHairlineDivider()
                                            if (!state.pickingFolder) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.claude_providers_page_select_all)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.SelectAll, null) },
                                                    onClick = { closeThen { visible.forEach { state.selected[it.path] = it } } }
                                                )
                                            }
                                            if (state.multiTab && !state.phoneTab) {
                                                DsActionItem(
                                                    text = { Text(if (state.tabMode) stringResource(R.string.file_explorer_turn_off_tabs) else stringResource(R.string.file_explorer_open_folders_in_tabs)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Tabs, null) },
                                                    trailingIcon = { DsCheckbox(checked = state.tabMode, onCheckedChange = null) },
                                                    onClick = { state.setTabsOn(!state.tabMode) }
                                                )
                                            }
                                            DsHairlineDivider()
                                            if (state.onOpenFolderInIde != null && state.side == ExplorerSide.BRIDGE) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.file_explorer_open_this_folder_in_ide)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Code, null) },
                                                    onClick = { closeThen { state.onOpenFolderInIde?.invoke(state.path) } }
                                                )
                                            }
                                            if (!state.pickingFolder && state.side == ExplorerSide.BRIDGE && !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.agclio_git_workbench_title)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Code, null) },
                                                    onClick = { closeThen { state.gitWorkbenchOpen = true } }
                                                )
                                            }
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.file_explorer_copy_folder_path)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Link, null) },
                                                onClick = { state.menuOpen = false; copyText(context, state.path); state.snack(context.getString(R.string.workspace_file_path_copied)) }
                                            )
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.file_explorer_folder_details)) },
                                            leadingIcon = { Icon(DsRoundedIcons.About, null) },
                                            onClick = {
                                                state.menuOpen = false
                                                state.detailsFor = ExplorerEntry(name = state.path.trimEnd('/').substringAfterLast('/').ifBlank { "/" }, path = state.path, isDir = true, childCount = state.entries.size)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (useCompactDialogBar) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = AgclioDesign.sizes.listRow)
                                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                        ) {
                            FileExplorerTopBarCircleButton(
                                icon = if (state.inDialog && state.history.isEmpty()) DsRoundedIcons.Close else DsRoundedIcons.Back,
                                contentDescription = stringResource(R.string.agent_approval_panel_back),
                                onClick = { if (!state.goBack()) state.onClose() },
                            )
                            FileExplorerPathTitleCapsule(
                                folderName = folderName,
                                subtitle = title?.takeIf { it.isNotBlank() } ?: pathSubtitle,
                                crumbs = crumbs,
                                currentPath = state.path,
                                expanded = pathMenuOpen,
                                onExpandedChange = { open ->
                                    if (open) { createMenuOpen = false; state.menuOpen = false }
                                    pathMenuOpen = open
                                },
                                onSelectPath = { target -> state.go(target) },
                                onCopyPath = copyCurrentPath,
                                onOpenPlaces = openPlaces,
                                modifier = Modifier.weight(1f),
                                fillMaxWidth = true,
                                keepDialogSubtitle = !title.isNullOrBlank(),
                            )
                            DsTopBarActionCapsule(
                                actions = listOf(
                                    DsTopBarCapsuleAction(
                                        icon = DsRoundedIcons.Search,
                                        contentDescription = searchDesc,
                                        onClick = { pathMenuOpen = false; state.searching = true },
                                    ),
                                    DsTopBarCapsuleAction(
                                        icon = DsRoundedIcons.More,
                                        contentDescription = moreDesc,
                                        onClick = { pathMenuOpen = false; createMenuOpen = false; state.viewOptionsOpen = false; state.menuOpen = true },
                                        menuExpanded = state.menuOpen,
                                        menuContent = overflowMenu,
                                    ),
                                )
                            )
                        }
                    } else {
                        val centerPathTitle: (@Composable () -> Unit)? = if (state.isProjectsPage) null else {
                            {
                                FileExplorerPathTitleCapsule(
                                    folderName = folderName,
                                    subtitle = pathSubtitle,
                                    crumbs = crumbs,
                                    currentPath = state.path,
                                    expanded = pathMenuOpen,
                                    onExpandedChange = { open ->
                                        if (open) { createMenuOpen = false; state.menuOpen = false }
                                        pathMenuOpen = open
                                    },
                                    onSelectPath = { target -> state.go(target) },
                                    onCopyPath = copyCurrentPath,
                                    onOpenPlaces = openPlaces,
                                )
                            }
                        }
                        DsTopBar(
                            title = if (state.isProjectsPage) stringResource(R.string.agy_cloud_ui_projects) else folderName,
                            navigationIcon = DsRoundedIcons.Back,
                            navigationDescription = stringResource(R.string.agent_approval_panel_back),
                            onNavigateBack = {
                                if (state.isProjectsPage) state.dockPage = FileDockPage.HOME
                                else if (!state.goBack()) state.onClose()
                            },
                            scrolled = state.contentScrolled,
                            centerContent = centerPathTitle,
                            titleHorizontalPadding = 96.dp,
                            applyEdgeMaterial = false
                        ) {
                            if (state.isProjectsPage) {
                                if (state.onProjectCreated != null && state.side == ExplorerSide.BRIDGE) {
                                    FileExplorerTopBarCircleButton(
                                        icon = DsRoundedIcons.Add,
                                        contentDescription = stringResource(R.string.explorer_dialogs_project_from_template),
                                        onClick = { state.newProjectOpen = true }
                                    )
                                }
                            } else {
                                DsTopBarActionCapsule(
                                    actions = listOf(
                                        DsTopBarCapsuleAction(
                                            icon = DsRoundedIcons.Add,
                                            contentDescription = createDesc,
                                            onClick = { pathMenuOpen = false; state.menuOpen = false; createMenuOpen = true },
                                            menuExpanded = createMenuOpen,
                                            menuContent = {
                                                DsAnchoredPopup(
                                                    expanded = createMenuOpen,
                                                    onDismissRequest = { createMenuOpen = false },
                                                    fitContent = true
                                                ) {
                                                    DsActionItem(
                                                        text = { Text(stringResource(R.string.file_explorer_new_folder)) },
                                                        leadingIcon = { Icon(DsRoundedIcons.FolderAdd, null) },
                                                        onClick = { createMenuOpen = false; state.newIsDir = true }
                                                    )
                                                    DsActionItem(
                                                        text = { Text(stringResource(R.string.file_explorer_new_file)) },
                                                        leadingIcon = { Icon(DsRoundedIcons.Add, null) },
                                                        onClick = { createMenuOpen = false; state.newIsDir = false }
                                                    )
                                                    if (state.onProjectCreated != null && state.side == ExplorerSide.BRIDGE) {
                                                        DsHairlineDivider()
                                                        DsActionItem(
                                                            text = { Text(stringResource(R.string.explorer_dialogs_project_from_template)) },
                                                            leadingIcon = { Icon(DsRoundedIcons.Rocket, null) },
                                                            onClick = { createMenuOpen = false; state.newProjectOpen = true }
                                                        )
                                                    }
                                                }
                                            },
                                        ),
                                        DsTopBarCapsuleAction(
                                            icon = DsRoundedIcons.More,
                                            contentDescription = moreDesc,
                                            onClick = { pathMenuOpen = false; createMenuOpen = false; state.viewOptionsOpen = false; state.menuOpen = true },
                                            menuExpanded = state.menuOpen,
                                            menuContent = overflowMenu,
                                        ),
                                    )
                                )
                            }
                        }
                    }
                }
                        }
                        if (jellySearchMorph) {
                            val searchFocus = remember { FocusRequester() }
                            DsJellySearchBarHost(
                                expanded = state.searching,
                                triggerOnEnd = false,
                                actionSlotSize = AgclioDesign.sizes.touchTarget,
                                gap = AgclioDesign.spacing.xs,
                                expandedRowPadding = PaddingValues(
                                    horizontal = AgclioDesign.spacing.md,
                                    vertical = AgclioDesign.spacing.xs,
                                ),
                                collapsedContent = normalContent,
                                expandedField = { fieldModifier ->
                                    LaunchedEffect(state.searching) {
                                        if (state.searching) searchFocus.requestFocus()
                                    }
                                    DsSearchField(
                                        value = state.query,
                                        onValueChange = ::updateSearchQuery,
                                        placeholder = stringResource(R.string.file_explorer_search_in, folderName.toString()),
                                        clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                                        onSearch = ::submitSearch,
                                        enabled = state.searching,
                                        floating = true,
                                        modifier = fieldModifier.focusRequester(searchFocus),
                                    )
                                },
                                expandedAction = {
                                    FileExplorerTopBarCircleButton(
                                        icon = DsRoundedIcons.Back,
                                        contentDescription = stringResource(R.string.file_explorer_close_search),
                                        onClick = ::closeSearch,
                                    )
                                },
                                expandedAccessory = {
                                    Row(
                                        Modifier.padding(
                                            start = AgclioDesign.spacing.screenHorizontal,
                                            top = 4.dp,
                                            bottom = 6.dp,
                                        ),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        DsPresetChip(
                                            label = stringResource(R.string.file_explorer_this_folder),
                                            selected = !state.deep,
                                            onClick = { selectSearchScope(false) },
                                        )
                                        DsPresetChip(
                                            label = stringResource(R.string.file_explorer_all_subfolders),
                                            selected = state.deep,
                                            onClick = { selectSearchScope(true) },
                                        )
                                    }
                                },
                            )
                        } else {
                            normalContent()
                        }
                    }
                }
            }
            if (state.showTabs && !state.selecting && !state.searching) {
                FolderTabs(
                    tabs = state.tabs.map { t ->
                        val label = when {
                            t.path == "~" -> if (t.side == ExplorerSide.PHONE) stringResource(R.string.workspace_file_phone) else stringResource(R.string.workspace_file_home)
                            t.side == ExplorerSide.PHONE && t.path.trimEnd('/') == PhoneSource.home -> stringResource(R.string.workspace_file_internal_storage)
                            else -> t.path.trimEnd('/').substringAfterLast('/').ifBlank { "/" }
                        }
                        FolderTab(t.id, label, t.side)
                    },
                    active = state.activeTab,
                    showSides = state.phoneTab,
                    bridgeName = bridgeTabName(context),
                    onOpen = state::openTab,
                    onClose = state::closeTab,
                    onAdd = state::addTab
                )
            } else if (state.phoneTab && !state.multiTab && !state.selecting && !state.searching && !state.showFloatingBottomDock) {
                SideTabs(
                    side = state.side,
                    bridgeName = bridgeTabName(context),
                    phoneName = phoneTabName(context),
                    bridgeIcon = if (state.isRemote) DsRoundedIcons.Monitor else DsRoundedIcons.Folder,
                    enabled = state.busy == null
                ) { state.switchSide(it) }
            }
            val transferProgress = state.busyProgress.takeIf { state.busy != null }
            when {
                transferProgress != null -> DsProgress(progress = transferProgress, showPercent = true, modifier = Modifier.fillMaxWidth())
                state.busy == null && (state.loading || state.deepLoading) -> DsLoadingRow(
                    label = stringResource(R.string.explorer_dialogs_reading),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
