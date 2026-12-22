package ai.antigem.ui.files

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.*
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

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
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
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
                    state.busyProgress?.takeIf { it.isFinite() && it in 0f..1f }?.let { fraction ->
                        DsProgress(
                            progress = fraction,
                            trackHeight = 3.dp,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.fillMaxWidth()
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
        val showSelectionToolbar = state.selecting && state.onPickFiles == null
        LaunchedEffect(showSelectionToolbar) {
            if (!showSelectionToolbar) state.selMenuOpen = false
        }
        DsOverlayVisibility(
            visible = showSelectionToolbar,
            enter = swapEnter,
            exit = swapExit,
        ) {
            val sel = state.selected.values.toList().ifEmpty { lastSelection }
            val selectedSide = state.side
            // The exit still draws the last selection; it must not act on it.
            fun withCurrentSelection(action: () -> Unit): () -> Unit = {
                if (sel.isNotEmpty() && state.onPickFiles == null && state.side == selectedSide &&
                    state.selected.values.toList() == sel
                ) action()
            }
            Box(
                Modifier
                    .then(if (showSelectionToolbar) Modifier else Modifier.clearAndSetSemantics {})
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.sm)
            ) {
                DsSelectionToolbar(
                    visible = true,
                    actions = listOf(
                        DsSelectionAction(
                            icon = DsIconKind.Copy,
                            label = stringResource(R.string.copy_text),
                            onClick = withCurrentSelection {
                                ExplorerClipboard.set(sel, move = false, state.side)
                                state.selected.clear()
                                state.snack(if (state.phoneTab) context.getString(R.string.workspace_file_copied_tabs) else context.getString(R.string.workspace_file_copied))
                            }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.Cut,
                            label = stringResource(R.string.file_explorer_cut),
                            onClick = withCurrentSelection {
                                ExplorerClipboard.set(sel, move = true, state.side)
                                state.selected.clear()
                                state.snack(if (state.phoneTab) context.getString(R.string.workspace_file_cut_tabs) else context.getString(R.string.workspace_file_cut))
                            }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.Share,
                            label = stringResource(R.string.share_text),
                            onClick = withCurrentSelection { state.shareEntries(sel) }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.Delete,
                            label = stringResource(R.string.browser_screen_delete),
                            destructive = true,
                            onClick = withCurrentSelection { state.deleteTargets = sel }
                        ),
                        DsSelectionAction(
                            icon = DsIconKind.More,
                            label = stringResource(R.string.text_selection_more),
                            onClick = withCurrentSelection { state.selMenuOpen = true }
                        )
                    )
                )
                Box(Modifier.align(Alignment.TopEnd)) {
                    DsAnchoredPopup(expanded = showSelectionToolbar && state.selMenuOpen, onDismissRequest = { state.selMenuOpen = false }, fitContent = true) {
                        DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_compress_to_zip)) }, leadingIcon = { Icon(DsRoundedIcons.FolderArchive, null) }, onClick = withCurrentSelection { state.selMenuOpen = false; state.compressTargets = sel })
                        DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_copy_to)) }, leadingIcon = { Icon(DsRoundedIcons.Copy, null) }, onClick = withCurrentSelection { state.selMenuOpen = false; state.destRequest = DestRequest(DestOp.COPY, sel, state.side) })
                        DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_move_to)) }, leadingIcon = { Icon(DsRoundedIcons.FolderMove, null) }, onClick = withCurrentSelection { state.selMenuOpen = false; state.destRequest = DestRequest(DestOp.MOVE, sel, state.side) })
                        if (sel.size == 1) {
                            DsActionItem(text = { Text(stringResource(R.string.agy_cloud_ui_rename)) }, leadingIcon = { Icon(DsRoundedIcons.Edit, null) }, onClick = withCurrentSelection { state.selMenuOpen = false; state.renameTarget = sel.first() })
                            DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_details)) }, leadingIcon = { Icon(DsRoundedIcons.About, null) }, onClick = withCurrentSelection { state.selMenuOpen = false; state.detailsFor = sel.first() })
                        }
                        DsActionItem(text = { Text(stringResource(R.string.file_explorer_copy_paths)) }, leadingIcon = { Icon(DsRoundedIcons.Link, null) }, onClick = withCurrentSelection {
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
