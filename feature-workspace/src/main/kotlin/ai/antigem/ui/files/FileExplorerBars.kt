package ai.antigem.ui.files

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private enum class FileTopBarMode { NORMAL, SELECTION, PICK_SELECTION, SEARCH }
private enum class FileMenuPage { MAIN, VIEW_OPTIONS }

@Composable
private fun FileExplorerTopBarCircleButton(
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
        val topBarMode = when {
            state.selecting && state.onPickFiles != null -> FileTopBarMode.PICK_SELECTION
            state.selecting -> FileTopBarMode.SELECTION
            state.searching -> FileTopBarMode.SEARCH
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
                        onQuery = { state.query = it; state.invalidateSearch(); if (state.deep) state.deepResults = null },
                        onBack = { state.invalidateSearch(); state.searching = false; state.query = ""; state.deepResults = null; state.deep = false },
                        onDeep = { d ->
                            state.invalidateSearch()
                            state.deep = d
                            state.deepResults = null
                            if (d && state.query.isNotBlank()) state.startDeepSearch()
                        },
                        onSubmit = {
                            focusManager.clearFocus()
                            if (state.query.isNotBlank()) {
                                state.deep = true
                                state.startDeepSearch()
                            }
                        }
                    )
                    FileTopBarMode.NORMAL -> Column(Modifier.fillMaxWidth()) {
                    var createMenuOpen by remember { mutableStateOf(false) }
                    val openPlaces: () -> Unit = {
                        state.placesOpen = true
                    }
                    val searchDesc = stringResource(R.string.browser_screen_search)
                    val createDesc = stringResource(R.string.workspace_folder_browser_dialog_create)
                    val moreDesc = stringResource(R.string.text_selection_more)
                    val useCompactDialogBar = state.inDialog || title != null || !state.showFloatingBottomDock
                    val overflowMenu: @Composable () -> Unit = {
                        DsAnchoredPopup(
                            expanded = state.menuOpen,
                            onDismissRequest = { state.menuOpen = false },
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
                                            onClick = { state.viewOptionsOpen = true }
                                        )
                                        DsHairlineDivider()
                                            if (!state.pickingFolder) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.claude_providers_page_select_all)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.SelectAll, null) },
                                                    onClick = { state.menuOpen = false; visible.forEach { state.selected[it.path] = it } }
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
                                                    onClick = { state.menuOpen = false; state.onOpenFolderInIde?.invoke(state.path) }
                                                )
                                            }
                                            if (!state.pickingFolder && state.side == ExplorerSide.BRIDGE && !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                                                DsActionItem(
                                                    text = { Text("Git 工作台") },
                                                    leadingIcon = { Icon(DsRoundedIcons.Code, null) },
                                                    onClick = { state.menuOpen = false; state.gitWorkbenchOpen = true }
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
                        val pillFill = dsMaterialCardColor(dsGroupedCardColor())
                        val pillBorder = BorderStroke(
                            AgclioDesign.borders.hairline,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                        )
                        val titleInteraction = remember { MutableInteractionSource() }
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
                            DsTopBarCapsuleSurface(
                                color = pillFill,
                                border = pillBorder,
                                backdropBase = dsGroupedCardColor(),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .animateContentSize(AppMotion.Springs.snappy(reducedMotion))
                                    .clip(CircleShape)
                                    .clickable(
                                        interactionSource = titleInteraction,
                                        indication = LocalIndication.current,
                                        role = Role.Button,
                                        onClick = openPlaces
                                    )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = AgclioDesign.spacing.md),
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
                                        contentDescription = stringResource(R.string.explorer_components_places),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    if (!title.isNullOrBlank()) {
                                        Text(
                                            text = "· $title",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(0.75f, fill = false)
                                        )
                                    }
                                }
                            }
                            DsTopBarActionCapsule(
                                actions = listOf(
                                    DsTopBarCapsuleAction(
                                        icon = DsRoundedIcons.Search,
                                        contentDescription = searchDesc,
                                        onClick = { state.searching = true },
                                    ),
                                    DsTopBarCapsuleAction(
                                        icon = DsRoundedIcons.More,
                                        contentDescription = moreDesc,
                                        onClick = { createMenuOpen = false; state.viewOptionsOpen = false; state.menuOpen = true },
                                        menuContent = overflowMenu,
                                    ),
                                )
                            )
                        }
                    } else {
                        val titleTrailingIcon: (@Composable () -> Unit)? = if (state.isProjectsPage) null else {
                            {
                                Icon(
                                    imageVector = DsRoundedIcons.Down,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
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
                            titleTrailing = titleTrailingIcon,
                            onTitleClick = if (state.isProjectsPage) null else openPlaces,
                            titleClickDescription = stringResource(R.string.explorer_components_places),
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
                                            onClick = { state.menuOpen = false; createMenuOpen = true },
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
                                            onClick = { createMenuOpen = false; state.viewOptionsOpen = false; state.menuOpen = true },
                                            menuContent = overflowMenu,
                                        ),
                                    )
                                )
                            }
                        }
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
            DsExpandableContent(expanded = !state.searching && !state.isProjectsPage && crumbs.size > 1) {
                BreadcrumbBar(
                    crumbs = crumbs,
                    onPlaces = {
                        state.placesOpen = true
                    },
                    onCrumb = { c -> if (c.path != state.path) state.go(c.path) },
                    onCopyPath = { copyText(context, state.path); state.snack(context.getString(R.string.workspace_file_path_copied)) },
                    showPlacesButton = false
                )
            }
            val transferProgress = state.busyProgress.takeIf { state.busy != null }
            when {
                transferProgress != null -> DsProgress(progress = transferProgress, modifier = Modifier.fillMaxWidth())
                state.busy == null && (state.loading || state.deepLoading) -> DsLoadingRow(
                    label = stringResource(R.string.explorer_dialogs_reading),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
internal fun FileExplorerBottomBar(
    state: FileExplorerState,
    folderName: String,
    confirmLabel: String,
    dockCollapseProgress: () -> Float = { 0f },
    onExpandDock: () -> Unit = {}
) {
    val context = state.context
    val reducedMotion = AgclioDesign.reducedMotion
    var lastSelection by remember { mutableStateOf<List<ExplorerEntry>>(emptyList()) }
    if (state.selecting && state.selected.isNotEmpty()) {
        lastSelection = state.selected.values.toList()
    }
    val swapEnter = remember(reducedMotion) {
        if (reducedMotion) EnterTransition.None
        else fadeIn(tween(AppMotion.Durations.NORMAL, easing = AppMotion.Easings.EmphasizedDecelerate)) +
            slideInVertically(tween(AppMotion.Durations.NORMAL, easing = AppMotion.Easings.EmphasizedDecelerate)) { it / 4 } +
            scaleIn(
                initialScale = 0.96f,
                transformOrigin = TransformOrigin(0.5f, 1f),
                animationSpec = tween(AppMotion.Durations.NORMAL, easing = AppMotion.Easings.EmphasizedDecelerate)
            )
    }
    val swapExit = remember(reducedMotion) {
        if (reducedMotion) ExitTransition.None
        else fadeOut(tween(AppMotion.Durations.MICRO, easing = AppMotion.Easings.Standard)) +
            slideOutVertically(tween(AppMotion.Durations.FAST, easing = AppMotion.Easings.Standard)) { it / 4 } +
            scaleOut(
                targetScale = 0.96f,
                transformOrigin = TransformOrigin(0.5f, 1f),
                animationSpec = tween(AppMotion.Durations.FAST, easing = AppMotion.Easings.Standard)
            )
    }
    val collapseFraction = if (state.showFloatingBottomDock) dockCollapseProgress().coerceIn(0f, 1f) else 0f
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        DsExpandableContent(expanded = state.busy != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsDockCollapseUpperStatus(progress = { collapseFraction }, sinkDistanceDp = 62.dp),
                contentAlignment = Alignment.Center
            ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .fillMaxWidth(1f - 0.24f * collapseFraction)
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(MaterialTheme.colorScheme.inverseSurface)
                    .clickable(enabled = collapseFraction > 0.2f) { onExpandDock() }
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    DsActivityIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.inverseOnSurface)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        (state.busy ?: "") + (state.busyTransferDetail?.let { "  " + it } ?: state.busyProgress?.let { "  ${(it * 100).toInt()}%" } ?: ""),
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.inverseOnSurface, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    if (state.busyTransferJob != null) {
                        DsButton(
                            text = stringResource(R.string.accounts_ui_cancel),
                            onClick = { state.busyTransferJob?.cancel() },
                            kind = DsButtonKind.TEXT,
                            containerColor = MaterialTheme.colorScheme.inverseOnSurface.copy(alpha = 0.14f),
                            contentColor = MaterialTheme.colorScheme.inverseOnSurface
                        )
                    }
                }
            }
            }
        }
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.BottomCenter
        ) {
        DsOverlayVisibility(
            visible = state.showFloatingBottomDock,
            enter = swapEnter,
            exit = swapExit,
        ) {
            FileExplorerFloatingBottomDock(
                state = state,
                modifier = Modifier.dsDockCollapseLowerLayer(
                    progress = dockCollapseProgress,
                    slideDistanceDp = 72.dp
                )
            )
        }
        DsOverlayVisibility(
            visible = state.selecting && state.onPickFiles == null,
            enter = swapEnter,
            exit = swapExit,
        ) {
            val sel = state.selected.values.toList().ifEmpty { lastSelection }
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.sm)
            ) {
                DsSelectionToolbar(
                    visible = true,
                    actions = listOf(
                        DsSelectionAction(
                            icon = DsIconKind.Copy,
                            label = stringResource(R.string.copy_text),
                            onClick = {
                                ExplorerClipboard.set(sel, move = false, state.side)
                                state.selected.clear()
                                state.snack(if (state.phoneTab) context.getString(R.string.workspace_file_copied_tabs) else context.getString(R.string.workspace_file_copied))
                            }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.Cut,
                            label = stringResource(R.string.file_explorer_cut),
                            onClick = {
                                ExplorerClipboard.set(sel, move = true, state.side)
                                state.selected.clear()
                                state.snack(if (state.phoneTab) context.getString(R.string.workspace_file_cut_tabs) else context.getString(R.string.workspace_file_cut))
                            }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.Share,
                            label = stringResource(R.string.share_text),
                            onClick = { state.shareEntries(sel) }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.Delete,
                            label = stringResource(R.string.browser_screen_delete),
                            destructive = true,
                            onClick = { state.deleteTargets = sel }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.More,
                            label = stringResource(R.string.text_selection_more),
                            onClick = { state.selMenuOpen = true }
                        )
                    )
                )
                Box(Modifier.align(Alignment.TopEnd)) {
                    DsAnchoredPopup(expanded = state.selMenuOpen, onDismissRequest = { state.selMenuOpen = false }, fitContent = true) {
                        DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_compress_to_zip)) }, leadingIcon = { Icon(DsRoundedIcons.FolderArchive, null) }, onClick = { state.selMenuOpen = false; state.compressTargets = sel })
                        DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_copy_to)) }, leadingIcon = { Icon(DsRoundedIcons.Copy, null) }, onClick = { state.selMenuOpen = false; state.destRequest = DestRequest(DestOp.COPY, sel, state.side) })
                        DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_move_to)) }, leadingIcon = { Icon(DsRoundedIcons.FolderMove, null) }, onClick = { state.selMenuOpen = false; state.destRequest = DestRequest(DestOp.MOVE, sel, state.side) })
                        if (sel.size == 1) {
                            DsActionItem(text = { Text(stringResource(R.string.agy_cloud_ui_rename)) }, leadingIcon = { Icon(DsRoundedIcons.Edit, null) }, onClick = { state.selMenuOpen = false; state.renameTarget = sel.first() })
                            DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_details)) }, leadingIcon = { Icon(DsRoundedIcons.About, null) }, onClick = { state.selMenuOpen = false; state.detailsFor = sel.first() })
                        }
                        DsActionItem(text = { Text(stringResource(R.string.file_explorer_copy_paths)) }, leadingIcon = { Icon(DsRoundedIcons.Link, null) }, onClick = {
                            state.selMenuOpen = false; copyText(context, sel.joinToString("\n") { it.path }); state.snack(context.getString(R.string.workspace_file_paths_copied))
                        })
                    }
                }
            }
        }
        val clipVisible = state.showClipboard && ExplorerClipboard.entries.isNotEmpty() && !state.selecting
        var lastClipCount by remember { mutableIntStateOf(0) }
        var lastClipFirstName by remember { mutableStateOf("") }
        var lastClipMove by remember { mutableStateOf(false) }
        var lastClipSide by remember { mutableStateOf(state.side) }
        if (ExplorerClipboard.entries.isNotEmpty()) {
            lastClipCount = ExplorerClipboard.entries.size
            lastClipFirstName = ExplorerClipboard.entries.first().name
            lastClipMove = ExplorerClipboard.move
            lastClipSide = ExplorerClipboard.side
        }
        DsExpandableContent(expanded = clipVisible, modifier = Modifier.fillMaxWidth()) {
            if (lastClipCount > 0) {
                // files from the other tab can be pasted here only where that tab exists (and not into a picker)
                val clipSide = lastClipSide
                val pasteable = clipSide == state.side || state.phoneTab
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsDockCollapseUpperStatus(progress = { collapseFraction }, sinkDistanceDp = 64.dp),
                    contentAlignment = Alignment.Center
                ) {
                    ClipboardBar(
                        count = lastClipCount,
                        firstName = lastClipFirstName,
                        move = lastClipMove,
                        enabled = state.busy == null && state.loaded && pasteable,
                        fromLabel = if (clipSide == state.side) null else if (clipSide == ExplorerSide.PHONE) stringResource(R.string.workspace_file_from_phone) else stringResource(R.string.workspace_file_from_bridge, bridgeTabName(context)),
                        collapseProgress = collapseFraction,
                        onExpandDock = onExpandDock,
                        onPaste = {
                            if (!ExplorerClipboard.isCurrent()) {
                                ExplorerClipboard.clear()
                                state.snack("剪贴板所属连接或 HOME 已切换，请重新选择文件。")
                            } else state.transfer(ExplorerClipboard.entries.toList(), state.path, ExplorerClipboard.move, null, from = clipSide, to = state.side)
                        },
                        onCancel = { ExplorerClipboard.clear() }
                    )
                }
            }
        }
        val onSave = state.onSave
        val onConfirmFolder = state.onConfirmFolder
        DsExpandableContent(expanded = onSave != null && !state.selecting, modifier = Modifier.fillMaxWidth()) {
            onSave?.let { saveAction ->
                SaveBar(
                    name = state.saveName,
                    folderName = folderName,
                    onName = { state.saveName = it },
                    enabled = state.loaded && state.saveName.isNotBlank() && !state.saveName.contains('/'),
                    onSave = {
                        val n = state.saveName.trim()
                        val folder = state.path
                        // checked now, not against the listing from when the folder was opened (a file may have
                        // been created there since: an earlier save, the agent, another app)
                        if (state.checkListing()) state.scope.launch {
                            val generation = state.listingGeneration
                            val result = if (state.side == ExplorerSide.BRIDGE)
                                FileExplorerApi.listScoped(folder, state.listedConnection, state.listedMarker)
                            else PhoneSource.list(folder)
                            if (generation != state.listingGeneration || folder != state.path || !state.checkListing()) return@launch
                            result.onSuccess { listing ->
                                if (listing.entries.any { it.name == n }) state.confirmOverwrite = n else saveAction(folder, n)
                            }.onFailure { state.snack(it.message ?: "无法检查目标文件是否已存在。") }
                        }
                    }
                )
            }
        }
        DsExpandableContent(expanded = onSave == null && onConfirmFolder != null && !state.selecting, modifier = Modifier.fillMaxWidth()) {
            onConfirmFolder?.let { confirmFolderAction ->
                ConfirmFolderBar(
                    folderName = folderName,
                    path = state.path,
                    label = confirmLabel,
                    storageHint = localStorageHint(context, state.side),
                    enabled = state.loaded && state.busy == null
                ) {
                    if (state.checkListing()) {
                        val confirmAt = state.onConfirmFolderAt
                        if (confirmAt != null) confirmAt(state.path, state.side) else confirmFolderAction(state.path)
                    }
                }
            }
        }
        }
    }
}

// ---------------- bars ----------------

@Composable
private fun SelectionTopBarChrome(
    count: Int,
    onClear: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    var previousCount by remember { mutableIntStateOf(count) }
    val direction = if (count >= previousCount) 1 else -1
    SideEffect { previousCount = count }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val navRotation by animateFloatAsState(
        targetValue = if (entered || reducedMotion) 0f else -90f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "selection_close_rotation",
    )
    val pillFill = dsMaterialCardColor(dsGroupedCardColor())
    val pillBorder = BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    Box(Modifier.fillMaxWidth().defaultMinSize(minHeight = AgclioDesign.sizes.listRow).padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
        FileExplorerTopBarCircleButton(
            icon = DsRoundedIcons.Close,
            contentDescription = stringResource(R.string.file_explorer_clear_selection),
            onClick = onClear,
            modifier = Modifier.align(Alignment.CenterStart),
            iconModifier = Modifier.graphicsLayer { rotationZ = navRotation },
        )
        DsTopBarCapsuleSurface(
            color = pillFill, border = pillBorder, backdropBase = dsGroupedCardColor(),
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 64.dp).animateContentSize(AppMotion.Springs.snappy(reducedMotion)),
        ) {
            DsRollingText(
                text = stringResource(R.string.file_explorer_selected, count.toString()),
                style = AgclioDesign.typography.pageTitle, color = MaterialTheme.colorScheme.onSurface, direction = direction,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            )
        }
        Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs), content = actions)
    }
}

/** Picking several files: what is selected and the button that picks them. */
@Composable
internal fun PickSelectionBar(
    count: Int,
    label: String,
    allSelected: Boolean,
    onClear: () -> Unit,
    onSelectAll: () -> Unit,
    onPick: () -> Unit
) {
    SelectionTopBarChrome(count = count, onClear = onClear) {
        DsIconButton(
            icon = if (allSelected) DsRoundedIcons.Deselect else DsRoundedIcons.SelectAll,
            label = stringResource(if (allSelected) R.string.file_explorer_clear_selection else R.string.file_explorer_select_all_files),
            onClick = onSelectAll,
            tint = MaterialTheme.colorScheme.onSurface
        )
        DsButton(
            text = "$label ($count)",
            onClick = onPick,
            enabled = count > 0,
            modifier = Modifier.padding(end = AgclioDesign.spacing.xs)
        )
    }
}

@Composable
internal fun SelectionBar(
    count: Int,
    allSelected: Boolean,
    scrolled: Boolean,
    onClear: () -> Unit,
    onSelectAll: () -> Unit
) {
    SelectionTopBarChrome(count = count, onClear = onClear) {
        DsIconButton(
            icon = if (allSelected) DsRoundedIcons.Deselect else DsRoundedIcons.SelectAll,
            label = stringResource(if (allSelected) R.string.file_explorer_clear_selection else R.string.claude_providers_page_select_all),
            onClick = onSelectAll,
            tint = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
internal fun SearchBar(
    query: String,
    folderName: String,
    deep: Boolean,
    onQuery: (String) -> Unit,
    onBack: () -> Unit,
    onDeep: (Boolean) -> Unit,
    onSubmit: () -> Unit
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val focus = remember { FocusRequester() }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        entered = true
        focus.requestFocus()
    }
    val backRotation by animateFloatAsState(
        targetValue = if (entered || reducedMotion) 0f else 90f,
        animationSpec = AppMotion.Springs.snappy(reducedMotion),
        label = "search_back_rotation",
    )
    Column(Modifier.fillMaxWidth().animateContentSize(AppMotion.Springs.snappy(reducedMotion))) {
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = AgclioDesign.sizes.listRow)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            FileExplorerTopBarCircleButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.file_explorer_close_search),
                onClick = onBack,
                iconModifier = Modifier.graphicsLayer { rotationZ = backRotation },
            )
            DsSearchField(
                value = query,
                onValueChange = onQuery,
                placeholder = stringResource(R.string.file_explorer_search_in, folderName.toString()),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                onSearch = onSubmit,
                floating = true,
                modifier = Modifier.weight(1f).focusRequester(focus)
            )
        }
        Row(Modifier.padding(start = AgclioDesign.spacing.screenHorizontal, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsPresetChip(label = stringResource(R.string.file_explorer_this_folder), selected = !deep, onClick = { onDeep(false) })
            DsPresetChip(label = stringResource(R.string.file_explorer_all_subfolders), selected = deep, onClick = { onDeep(true) })
        }
    }
}

@Composable
internal fun ClipboardBar(
    count: Int,
    firstName: String,
    move: Boolean,
    enabled: Boolean,
    fromLabel: String? = null,
    collapseProgress: Float = 0f,
    onExpandDock: () -> Unit = {},
    onPaste: () -> Unit,
    onCancel: () -> Unit
) {
    val isDark = ai.antigem.theme.isAppInDarkTheme()
    val p = collapseProgress.coerceIn(0f, 1f)
    val barShape = RoundedCornerShape(AgclioDesign.radii.cardGroup + 6.dp * p)
    val barBase = dsGroupedCardColor()
    val barGlass = dsMaterialHasBackdrop()
    val barBackdropMod = if (barGlass) {
        Modifier.dsMaterialBackdrop(barShape, barBase, pressedScale = 1.01f)
    } else {
        Modifier.dsSubtleSpecularHighlight(barShape)
    }
    Surface(
        shape = barShape,
        color = if (barGlass) Color.Transparent else dsMaterialCardColor(barBase),
        border = dsFloatingControlBorder(),
        shadowElevation = AgclioDesign.elevation.flat,
        modifier = Modifier
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 6.dp)
            .fillMaxWidth(1f - 0.28f * p)
            .dsFloatingControlElevation(shape = barShape, isDark = isDark)
            .then(barBackdropMod)
            .clickable(enabled = p > 0.25f) { onExpandDock() }
    ) {
        Row(
            Modifier.padding(
                start = 14.dp,
                end = 10.dp,
                top = (10f - 2f * p).dp,
                bottom = (10f - 2f * p).dp
            ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(if (move) DsRoundedIcons.Cut else DsRoundedIcons.Copy, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "${if (move) "移动" else "复制"} ${if (count == 1) "「$firstName」" else "$count 项"}",
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis
                )
                if (p < 0.7f) {
                    Text(
                        if (fromLabel != null) stringResource(R.string.file_explorer_open_the_destination_then_paste, (fromLabel.replaceFirstChar { it.uppercase() }).toString()) else stringResource(R.string.file_explorer_open_the_destination_then_paste_2),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = (1f - p * 1.6f).coerceIn(0f, 1f)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (p < 0.65f) {
                DsButton(
                    text = stringResource(R.string.accounts_ui_cancel),
                    onClick = onCancel,
                    kind = DsButtonKind.TEXT,
                    size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT
                )
                Spacer(Modifier.width(AgclioDesign.spacing.xs))
            }
            DsButton(
                text = stringResource(R.string.paste_text),
                leadingIcon = DsRoundedIcons.Paste,
                kind = DsButtonKind.PRIMARY,
                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                enabled = enabled,
                onClick = onPaste
            )
        }
    }
}

@Composable
internal fun ConfirmFolderBar(
    folderName: String,
    path: String,
    label: String,
    storageHint: String? = null,
    enabled: Boolean,
    onConfirm: () -> Unit
) {
    val subtitle = if (!storageHint.isNullOrBlank()) "$path · $storageHint" else path
    DsCard(
        containerColor = dsMaterialCardColor(dsGroupedCardColor()),
        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        cornerRadius = AgclioDesign.radii.cardGroup,
        contentPadding = PaddingValues(0.dp),
        flat = true,
        modifier = Modifier.padding(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.sm
        )
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExplorerFolderIcon(24.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    folderName,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    subtitle,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis
                )
            }
            Spacer(Modifier.width(10.dp))
            DsPrimaryPillButton(
                text = label,
                leadingIcon = DsRoundedIcons.Check,
                enabled = enabled,
                onClick = onConfirm
            )
        }
    }
}

@Composable
internal fun SaveBar(name: String, folderName: String, onName: (String) -> Unit, enabled: Boolean, onSave: () -> Unit) {
    Box(Modifier.fillMaxWidth().background(dsGroupedCardColor())) {
        Column {
            DsHairlineDivider()
            Column(Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 10.dp)) {
                Text(stringResource(R.string.file_explorer_save_in, folderName.toString()), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DsTextField(
                        value = name,
                        onValueChange = onName,
                        singleLine = true,
                        placeholder = stringResource(R.string.file_explorer_file_name),
                        leadingIcon = { Icon(DsRoundedIcons.File, null) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (enabled) onSave() }),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(10.dp))
                    DsButton(
                        text = stringResource(R.string.claude_providers_page_save),
                        onClick = onSave,
                        enabled = enabled,
                        leadingIcon = DsRoundedIcons.Save
                    )
                }
            }
        }
    }
}

/** The two tabs while the bridge is on another machine: its files, and this phone's. */
@Composable
internal fun SideTabs(
    side: ExplorerSide,
    bridgeName: String,
    phoneName: String,
    bridgeIcon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onSide: (ExplorerSide) -> Unit
) {
    val options = listOf(
        DsSegmentOption(ExplorerSide.BRIDGE, bridgeName),
        DsSegmentOption(ExplorerSide.PHONE, phoneName)
    )
    DsSlidingSelector(
        options = options,
        selected = side,
        onSelect = onSide,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
        style = DsSlidingSelectorStyle.Soft,
        size = DsSlidingSelectorSize.Compact,
        equalWidth = true,
        enabled = enabled,
        interactionEnabled = enabled,
        dragToSelect = true
    ) { option, isHighlighted, contentColor ->
        val icon = if (option.value == ExplorerSide.BRIDGE) bridgeIcon else DsRoundedIcons.Device
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
        ) {
            Icon(icon, null, tint = contentColor, modifier = Modifier.size(16.dp))
            Text(
                option.label,
                fontSize = 13.sp,
                fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = contentColor
            )
        }
    }
}

internal data class FolderTab(val id: Long, val label: String, val side: ExplorerSide)

/**
 * The Files screen's tabs: one folder each (tap to show it, × to close, + for a new one; with this phone and the bridge's
 * machine both there, + asks which).
 */
@Composable
internal fun FolderTabs(
    tabs: List<FolderTab>,
    active: Int,
    showSides: Boolean,
    bridgeName: String,
    onOpen: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onAdd: (ExplorerSide) -> Unit
) {
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(active, tabs.size) { if (active in tabs.indices) listState.animateScrollToItem(active) }
    var addMenu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.lazy.LazyRow(
            state = listState,
            modifier = Modifier.weight(1f).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(horizontal = 4.dp)
        ) {
            items(tabs.size, key = { tabs[it].id }) { i ->
                val t = tabs[i]
                val on = i == active
                val tabShape = RoundedCornerShape(AgclioDesign.radii.md)
                Box(
                    modifier = Modifier
                        .heightIn(min = AgclioDesign.sizes.topBarCircleButton)
                        .clip(tabShape)
                        .background(if (on) dsSoftSelectedFill() else dsGroupedCardColor())
                        .border(
                            width = if (on) 1.dp else AgclioDesign.borders.hairline,
                            color = if (on) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            shape = tabShape
                        )
                        .selectable(selected = on, role = Role.Tab) { onOpen(i) },
                    contentAlignment = Alignment.Center
                ) {
                    Row(Modifier.padding(start = 10.dp, end = if (tabs.size > 1) 2.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            when {
                                showSides && t.side == ExplorerSide.PHONE -> DsRoundedIcons.Device
                                showSides -> DsRoundedIcons.Monitor
                                else -> DsRoundedIcons.Folder
                            },
                            null,
                            tint = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            t.label, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp)
                        )
                        if (tabs.size > 1) {
                            DsIconButton(
                                icon = DsRoundedIcons.Close,
                                label = stringResource(R.string.browser_screen_close_tab),
                                onClick = { onClose(i) },
                                modifier = Modifier.size(AgclioDesign.sizes.composerActionButton),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                iconSize = AgclioDesign.iconSizes.xs
                            )
                        }
                    }
                }
            }
        }
        Box {
            DsIconButton(
                icon = DsRoundedIcons.Add,
                label = stringResource(R.string.browser_screen_new_tab_2),
                onClick = { if (showSides) addMenu = true else onAdd(ExplorerSide.BRIDGE) },
                tint = LocalContentColor.current,
                iconSize = 24.dp
            )
            DsAnchoredPopup(expanded = addMenu, onDismissRequest = { addMenu = false }, fitContent = true) {
                DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_tab_on, bridgeName.toString())) }, leadingIcon = { Icon(DsRoundedIcons.Monitor, null) },
                    onClick = { addMenu = false; onAdd(ExplorerSide.BRIDGE) })
                DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_tab_on_this_phone)) }, leadingIcon = { Icon(DsRoundedIcons.Device, null) },
                    onClick = { addMenu = false; onAdd(ExplorerSide.PHONE) })
            }
        }
    }
}

@Composable
private fun FloatingDockTabContent(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    highlighted: Boolean,
    contentColor: androidx.compose.ui.graphics.Color
) {
    Column(
        modifier = Modifier.widthIn(min = 60.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun FileExplorerFloatingBottomDock(
    state: FileExplorerState,
    modifier: Modifier = Modifier
) {
    val context = state.context
    val dockHeight = 58.dp
    Row(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val dockBase = dsGroupedCardColor()
        DsTopBarCapsuleSurface(
            color = dsMaterialCardColor(dockBase),
            border = dsFloatingControlBorder(),
            backdropBase = dockBase,
            modifier = Modifier.height(dockHeight),
        ) {
            Box(Modifier.padding(4.dp)) {
                DsMorphingContent(
                    targetState = state.phoneTab,
                    modifier = Modifier.fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                    label = "file_explorer_dock_mode"
                ) { isPhoneTab ->
                    if (isPhoneTab) {
                        val bridgeIcon = if (state.isRemote) DsRoundedIcons.Monitor else DsRoundedIcons.Terminal
                        val options = listOf(
                            DsSegmentOption(ExplorerSide.BRIDGE, bridgeTabName(context)),
                            DsSegmentOption(ExplorerSide.PHONE, phoneTabName(context))
                        )
                        DsSlidingSelector(
                            options = options,
                            selected = state.side,
                            onSelect = { target ->
                                if (target != state.side && state.busy == null) {
                                    if (state.showTabs) {
                                        val existing = state.tabs.indexOfFirst { it.side == target }
                                        if (existing >= 0) state.openTab(existing) else state.addTab(target)
                                    } else {
                                        state.switchSide(target)
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxHeight(),
                            style = DsSlidingSelectorStyle.Soft,
                            enabled = state.busy == null,
                            interactionEnabled = state.busy == null,
                            dragToSelect = true,
                            contentPadding = PaddingValues(0.dp),
                            itemSpacing = 2.dp,
                            itemContentPadding = PaddingValues(horizontal = 22.dp, vertical = 4.dp),
                            minItemHeight = 50.dp
                        ) { option, isHighlighted, contentColor ->
                            FloatingDockTabContent(
                                icon = if (option.value == ExplorerSide.BRIDGE) bridgeIcon else DsRoundedIcons.Device,
                                label = option.label,
                                highlighted = isHighlighted,
                                contentColor = contentColor
                            )
                        }
                    } else {
                        val currentPath = state.path.trimEnd('/')
                        val atHome = currentPath == "~" || (state.home.isNotBlank() && currentPath == state.home.trimEnd('/'))
                        val options = listOf(
                            DsSegmentOption(FileDockPage.HOME, stringResource(R.string.workspace_file_home)),
                            DsSegmentOption(FileDockPage.PROJECTS, stringResource(R.string.agy_cloud_ui_projects))
                        )
                        DsSlidingSelector(
                            options = options,
                            selected = state.dockPage,
                            onSelect = { target ->
                                if (state.busy != null) return@DsSlidingSelector
                                when (target) {
                                    FileDockPage.HOME -> {
                                        if (state.dockPage != FileDockPage.HOME) {
                                            state.dockPage = FileDockPage.HOME
                                        } else if (!atHome) {
                                            state.go("~")
                                        }
                                    }
                                    FileDockPage.PROJECTS -> {
                                        state.dockPage = FileDockPage.PROJECTS
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxHeight(),
                            style = DsSlidingSelectorStyle.Soft,
                            enabled = state.busy == null,
                            interactionEnabled = state.busy == null,
                            dragToSelect = true,
                            contentPadding = PaddingValues(0.dp),
                            itemSpacing = 2.dp,
                            itemContentPadding = PaddingValues(horizontal = 22.dp, vertical = 4.dp),
                            minItemHeight = 50.dp
                        ) { option, isHighlighted, contentColor ->
                            FloatingDockTabContent(
                                icon = if (option.value == FileDockPage.HOME) DsRoundedIcons.Home else DsRoundedIcons.Folder,
                                label = option.label,
                                highlighted = isHighlighted,
                                contentColor = contentColor
                            )
                        }
                    }
                }
            }
        }
        val searchInteraction = remember { MutableInteractionSource() }
        DsTopBarCapsuleSurface(
            color = dsMaterialCardColor(dockBase),
            border = dsFloatingControlBorder(),
            backdropBase = dockBase,
            modifier = Modifier.size(dockHeight).pressScaleFeedback(searchInteraction),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = searchInteraction,
                        indication = LocalIndication.current,
                        role = Role.Button
                    ) {
                        state.dockPage = FileDockPage.HOME
                        state.searching = true
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Search,
                    contentDescription = stringResource(R.string.browser_screen_search),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}
