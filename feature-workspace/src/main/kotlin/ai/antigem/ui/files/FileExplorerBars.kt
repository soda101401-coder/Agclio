package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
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
                    if (title != null) {
                        Text(
                            title,
                            style = AgclioDesign.typography.sectionTitle,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(
                                start = AgclioDesign.spacing.screenHorizontal,
                                end = AgclioDesign.spacing.screenHorizontal,
                                top = AgclioDesign.spacing.xs
                            )
                        )
                    }
                    DsTopBar(
                        title = folderName,
                        navigationIcon = if (state.inDialog && state.history.isEmpty()) DsRoundedIcons.Close else DsRoundedIcons.Back,
                        navigationDescription = stringResource(R.string.agent_approval_panel_back),
                        onNavigateBack = { if (!state.goBack()) state.onClose() },
                        scrolled = state.contentScrolled,
                        applyEdgeMaterial = false
                    ) {
                        if (!state.showFloatingBottomDock) {
                            DsIconButton(
                                icon = DsRoundedIcons.Search,
                                label = stringResource(R.string.browser_screen_search),
                                onClick = { state.searching = true },
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        DsIconButton(
                            icon = if (settings.grid) DsRoundedIcons.List else DsRoundedIcons.Grid,
                            label = if (settings.grid) stringResource(R.string.file_explorer_list_view) else stringResource(R.string.file_explorer_grid_view),
                            onClick = { ExplorerPrefs.update { it.copy(grid = !it.grid) } },
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.text_selection_more),
                                onClick = { state.viewOptionsOpen = false; state.menuOpen = true },
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                            DsAnchoredPopup(
                                expanded = state.menuOpen,
                                onDismissRequest = { state.menuOpen = false; state.viewOptionsOpen = false },
                                fitContent = true
                            ) {
                                if (state.viewOptionsOpen) {
                                    var remembered by remember { mutableIntStateOf(ExplorerPrefs.rememberedExtensions().size) }
                                    ViewOptionsContent(
                                        settings, state.pickingFolder,
                                        onChange = { ExplorerPrefs.update(it) },
                                        rememberedCount = remembered,
                                        onForgetChoices = { ExplorerPrefs.forgetChoices(); remembered = 0; state.snack(context.getString(R.string.workspace_file_open_with_cleared)) }
                                    )
                                } else {
                                    DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_folder)) }, leadingIcon = { Icon(DsRoundedIcons.FolderAdd, null) }, onClick = { state.menuOpen = false; state.newIsDir = true })
                                    DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_file)) }, leadingIcon = { Icon(DsRoundedIcons.Add, null) }, onClick = { state.menuOpen = false; state.newIsDir = false })
                                    if (state.onProjectCreated != null && state.side == ExplorerSide.BRIDGE) {
                                        DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_project_from_template)) }, leadingIcon = { Icon(DsRoundedIcons.Rocket, null) }, onClick = { state.menuOpen = false; state.newProjectOpen = true })
                                    }
                                    DsHairlineDivider()
                                    if (state.multiTab && !state.phoneTab) {
                                        DsActionItem(
                                            text = { Text(if (state.tabMode) stringResource(R.string.file_explorer_turn_off_tabs) else stringResource(R.string.file_explorer_open_folders_in_tabs)) },
                                            leadingIcon = { Icon(DsRoundedIcons.Tabs, null) },
                                            trailingIcon = { DsCheckbox(checked = state.tabMode, onCheckedChange = null) },
                                            onClick = { state.setTabsOn(!state.tabMode) }
                                        )
                                    }
                                    if (!state.pickingFolder) DsActionItem(text = { Text(stringResource(R.string.claude_providers_page_select_all)) }, leadingIcon = { Icon(DsRoundedIcons.SelectAll, null) }, onClick = { state.menuOpen = false; visible.forEach { state.selected[it.path] = it } })
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.file_explorer_show_hidden_files)) },
                                        leadingIcon = { Icon(if (settings.showHidden) DsRoundedIcons.Eye else DsRoundedIcons.EyeOff, null) },
                                        trailingIcon = { DsCheckbox(checked = settings.showHidden, onCheckedChange = null) },
                                        onClick = { ExplorerPrefs.update { it.copy(showHidden = !it.showHidden) } }
                                    )
                                    DsActionItem(text = { Text(stringResource(R.string.file_explorer_sort_view)) }, leadingIcon = { Icon(DsRoundedIcons.Sort, null) }, onClick = { state.viewOptionsOpen = true })
                                    DsActionItem(text = { Text(stringResource(R.string.agent_sheet_ui_refresh)) }, leadingIcon = { Icon(DsRoundedIcons.Refresh, null) }, onClick = { state.menuOpen = false; state.reload(silent = false) })
                                    DsHairlineDivider()
                                    if (state.onOpenFolderInIde != null && state.side == ExplorerSide.BRIDGE) {
                                        DsActionItem(text = { Text(stringResource(R.string.file_explorer_open_this_folder_in_ide)) }, leadingIcon = { Icon(DsRoundedIcons.Code, null) }, onClick = { state.menuOpen = false; state.onOpenFolderInIde?.invoke(state.path) })
                                    }
                                    DsActionItem(text = { Text(stringResource(R.string.file_explorer_copy_folder_path)) }, leadingIcon = { Icon(DsRoundedIcons.Link, null) }, onClick = { state.menuOpen = false; copyText(context, state.path); state.snack(context.getString(R.string.workspace_file_path_copied)) })
                                    DsActionItem(text = { Text(stringResource(R.string.file_explorer_folder_details)) }, leadingIcon = { Icon(DsRoundedIcons.About, null) }, onClick = {
                                        state.menuOpen = false
                                        state.detailsFor = ExplorerEntry(name = state.path.trimEnd('/').substringAfterLast('/').ifBlank { "/" }, path = state.path, isDir = true, childCount = state.entries.size)
                                    })
                                }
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
            if (!state.searching) {
                BreadcrumbBar(
                    crumbs = crumbs,
                    onPlaces = {
                        state.placesOpen = true
                        state.scope.launch { state.roots = state.src().roots().second }
                    },
                    onCrumb = { c -> if (c.path != state.path) state.go(c.path) },
                    onCopyPath = { copyText(context, state.path); state.snack(context.getString(R.string.workspace_file_path_copied)) }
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
    confirmLabel: String
) {
    val context = state.context
    val reducedMotion = AgclioDesign.reducedMotion
    var lastSelection by remember { mutableStateOf<List<ExplorerEntry>>(emptyList()) }
    if (state.selecting && state.selected.isNotEmpty()) {
        lastSelection = state.selected.values.toList()
    }
    Column(Modifier.fillMaxWidth().animateContentSize(AppMotion.Springs.snappy(reducedMotion))) {
        DsExpandableContent(expanded = state.busy != null) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(MaterialTheme.colorScheme.inverseSurface)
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
        AnimatedVisibility(
            visible = state.selecting && state.onPickFiles == null,
            enter = AppMotion.Transitions.selectionBarEnter(reducedMotion),
            exit = AppMotion.Transitions.selectionBarExit(reducedMotion),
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
        if (state.showClipboard && ExplorerClipboard.entries.isNotEmpty() && !state.selecting) {
            // files from the other tab can be pasted here only where that tab exists (and not into a picker)
            val clipSide = ExplorerClipboard.side
            val pasteable = clipSide == state.side || state.phoneTab
            ClipboardBar(
                count = ExplorerClipboard.entries.size,
                firstName = ExplorerClipboard.entries.first().name,
                move = ExplorerClipboard.move,
                enabled = state.busy == null && state.loaded && pasteable,
                fromLabel = if (clipSide == state.side) null else if (clipSide == ExplorerSide.PHONE) stringResource(R.string.workspace_file_from_phone) else stringResource(R.string.workspace_file_from_bridge, bridgeTabName(context)),
                onPaste = {
                    if (!ExplorerClipboard.isCurrent()) {
                        ExplorerClipboard.clear()
                        state.snack("剪贴板所属连接或 HOME 已切换，请重新选择文件。")
                    } else state.transfer(ExplorerClipboard.entries.toList(), state.path, ExplorerClipboard.move, null, from = clipSide, to = state.side)
                },
                onCancel = { ExplorerClipboard.clear() }
            )
        }
        val onSave = state.onSave
        val onConfirmFolder = state.onConfirmFolder
        if (onSave != null && !state.selecting) {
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
                            if (listing.entries.any { it.name == n }) state.confirmOverwrite = n else onSave(folder, n)
                        }.onFailure { state.snack(it.message ?: "无法检查目标文件是否已存在。") }
                    }
                }
            )
        } else if (onConfirmFolder != null && !state.selecting) {
            ConfirmFolderBar(
                folderName = folderName,
                path = state.path,
                label = confirmLabel,
                storageHint = localStorageHint(context, state.side),
                enabled = state.loaded && state.busy == null
            ) {
                if (state.checkListing()) {
                    val confirmAt = state.onConfirmFolderAt
                    if (confirmAt != null) confirmAt(state.path, state.side) else onConfirmFolder(state.path)
                }
            }
        }
    }
}

@Composable
internal fun FileExplorerFab(state: FileExplorerState) {
    AnimatedVisibility(
        !state.selecting && !state.searching && state.loaded && !state.showFloatingBottomDock,
        enter = AppMotion.Transitions.selectionEnter(AgclioDesign.reducedMotion),
        exit = AppMotion.Transitions.selectionExit(AgclioDesign.reducedMotion)
    ) {
        DsCircleIconButton(
            icon = DsRoundedIcons.Add,
            contentDescription = stringResource(R.string.workspace_folder_browser_dialog_create),
            onClick = { state.createOpen = true },
            modifier = Modifier.padding(end = 16.dp, bottom = 16.dp),
            size = 44.dp,
            containerColor = dsHighContrastFill(),
            contentColor = dsOnHighContrastFill(),
            border = null
        )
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
        DsCircleIconButton(
            icon = DsRoundedIcons.Close,
            contentDescription = stringResource(R.string.file_explorer_clear_selection),
            onClick = onClear,
            modifier = Modifier.align(Alignment.CenterStart).graphicsLayer { rotationZ = navRotation },
        )
        DsTopBarCapsuleSurface(
            color = pillFill, border = pillBorder, backdropBase = dsGroupedCardColor(),
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 56.dp).animateContentSize(AppMotion.Springs.snappy(reducedMotion)),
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
            label = stringResource(R.string.file_explorer_select_all_files),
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
            label = stringResource(R.string.claude_providers_page_select_all),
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
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            DsIconButton(
                icon = DsRoundedIcons.Back,
                label = stringResource(R.string.file_explorer_close_search),
                onClick = onBack,
                tint = LocalContentColor.current,
                iconSize = 24.dp,
                modifier = Modifier.graphicsLayer { rotationZ = backRotation },
            )
            DsSearchField(
                value = query,
                onValueChange = onQuery,
                placeholder = stringResource(R.string.file_explorer_search_in, folderName.toString()),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                onSearch = onSubmit,
                modifier = Modifier.weight(1f).padding(end = 8.dp).focusRequester(focus)
            )
        }
        Row(Modifier.padding(start = AgclioDesign.spacing.screenHorizontal, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsPresetChip(label = stringResource(R.string.file_explorer_this_folder), selected = !deep, onClick = { onDeep(false) })
            DsPresetChip(label = stringResource(R.string.file_explorer_all_subfolders), selected = deep, onClick = { onDeep(true) })
        }
    }
}

@Composable
internal fun ClipboardBar(count: Int, firstName: String, move: Boolean, enabled: Boolean, fromLabel: String? = null, onPaste: () -> Unit, onCancel: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(AgclioDesign.radii.cardGroup),
        color = dsGroupedCardColor(),
        border = androidx.compose.foundation.BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 4.dp,
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 6.dp).fillMaxWidth()
    ) {
        Row(Modifier.padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (move) DsRoundedIcons.Cut else DsRoundedIcons.Copy, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "${if (move) "移动" else "复制"} ${if (count == 1) "「$firstName」" else "$count 项"}",
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis
                )
                Text(
                    if (fromLabel != null) stringResource(R.string.file_explorer_open_the_destination_then_paste, (fromLabel.replaceFirstChar { it.uppercase() }).toString()) else stringResource(R.string.file_explorer_open_the_destination_then_paste_2),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            DsButton(
                text = stringResource(R.string.accounts_ui_cancel),
                onClick = onCancel,
                kind = DsButtonKind.TEXT,
                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT
            )
            Spacer(Modifier.width(AgclioDesign.spacing.xs))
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
    Box(Modifier.fillMaxWidth().background(dsGroupedCardColor())) {
        Column {
            DsHairlineDivider()
            Row(Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                ExplorerFolderIcon(24.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(folderName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(path, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    if (!storageHint.isNullOrBlank()) {
                        Text(
                            storageHint,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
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
    Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        @Composable
        fun Tab(s: ExplorerSide, label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier) {
            val on = s == side
            val tabShape = RoundedCornerShape(AgclioDesign.radii.md)
            Box(
                modifier = modifier
                    .heightIn(min = AgclioDesign.sizes.topBarCircleButton)
                    .clip(tabShape)
                    .background(if (on) dsSoftSelectedFill() else dsGroupedCardColor())
                    .border(
                        width = if (on) 1.dp else AgclioDesign.borders.hairline,
                        color = if (on) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        shape = tabShape
                    )
                    .selectable(selected = on, enabled = enabled || on, role = Role.Tab) { onSide(s) },
                contentAlignment = Alignment.Center
            ) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Icon(icon, null, tint = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(7.dp))
                    Text(label, fontSize = 13.5.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Tab(ExplorerSide.BRIDGE, bridgeName, bridgeIcon, Modifier.weight(1f))
        Tab(ExplorerSide.PHONE, phoneName, DsRoundedIcons.Device, Modifier.weight(1f))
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
internal fun FloatingExplorerTab(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val bg = if (selected) dsSoftSelectedFill() else androidx.compose.ui.graphics.Color.Transparent
    val fg = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier
            .widthIn(min = 82.dp)
            .fillMaxHeight()
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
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
        DsFloatingPopover(
            modifier = Modifier.height(dockHeight),
            cornerRadius = 999.dp,
            contentPadding = PaddingValues(4.dp),
            backdrop = true
        ) {
            Row(
                modifier = Modifier.fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (state.phoneTab) {
                    val bridgeSelected = state.side == ExplorerSide.BRIDGE
                    val phoneSelected = state.side == ExplorerSide.PHONE
                    val switchFloatingSide: (ExplorerSide) -> Unit = { target ->
                        if (target != state.side && state.busy == null) {
                            if (state.showTabs) {
                                val existing = state.tabs.indexOfFirst { it.side == target }
                                if (existing >= 0) state.openTab(existing) else state.addTab(target)
                            } else {
                                state.switchSide(target)
                            }
                        }
                    }
                    FloatingExplorerTab(
                        icon = if (state.isRemote) DsRoundedIcons.Monitor else DsRoundedIcons.Terminal,
                        label = bridgeTabName(context),
                        selected = bridgeSelected,
                        enabled = state.busy == null,
                        onClick = { switchFloatingSide(ExplorerSide.BRIDGE) }
                    )
                    FloatingExplorerTab(
                        icon = DsRoundedIcons.Device,
                        label = phoneTabName(context),
                        selected = phoneSelected,
                        enabled = state.busy == null,
                        onClick = { switchFloatingSide(ExplorerSide.PHONE) }
                    )
                } else {
                    val atHome = state.path == state.home || state.path == "~"
                    FloatingExplorerTab(
                        icon = DsRoundedIcons.Home,
                        label = stringResource(R.string.workspace_file_home),
                        selected = atHome,
                        enabled = state.busy == null,
                        onClick = { if (!atHome) state.go("~") }
                    )
                    FloatingExplorerTab(
                        icon = DsRoundedIcons.Folder,
                        label = stringResource(R.string.agy_cloud_ui_projects),
                        selected = !atHome,
                        enabled = state.busy == null,
                        onClick = {
                            state.placesOpen = true
                            state.scope.launch { state.roots = state.src().roots().second }
                        }
                    )
                }
            }
        }
        DsFloatingPopover(
            modifier = Modifier.size(dockHeight),
            cornerRadius = 999.dp,
            contentPadding = PaddingValues(0.dp),
            backdrop = true
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { state.searching = true },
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
