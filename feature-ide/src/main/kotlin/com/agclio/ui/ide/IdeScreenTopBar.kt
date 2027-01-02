package com.agclio.ui.ide

import com.agclio.core.resources.R
import com.agclio.data.daemon.FileSaveResult
import com.agclio.data.daemon.GitApiClient
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.daemon.OpenTab
import com.agclio.data.daemon.ProjectItem
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonAnchoredPopup
import com.agclio.ui.designsystem.DsCompactSearchField
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsScrollDockCollapseState
import com.agclio.ui.designsystem.DsTopBarCapsuleSurface
import com.agclio.ui.designsystem.animatedProgress
import com.agclio.ui.designsystem.dsDockCollapseLowerLayer
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsMaterialCardColor
import com.agclio.ui.designsystem.dsReadableForeground
import com.agclio.ui.designsystem.dsReportButtonAnchor
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IdeNavigationDrawerSheet(
    drawerState: DrawerState,
    activeProject: ProjectItem?,
    allProjects: List<ProjectItem>,
    isVisible: Boolean,
    coroutineScope: CoroutineScope,
    onProjectChanged: (String) -> Unit,
    onOpenFileManager: () -> Unit
) {
    val diffLoadFailed = stringResource(R.string.agclio_git_workbench_diff_failed)
    com.agclio.theme.DarkWorkspaceTheme {
        ModalDrawerSheet(
            drawerState = drawerState,
            drawerContainerColor = com.agclio.theme.AppColors.current.editorPanel,
            drawerContentColor = com.agclio.theme.AppColors.current.editorText,
            modifier = Modifier.width(300.dp)
        ) {
            // One shared file explorer; Git is loaded only when explicitly requested.
            var showGit by remember(drawerState.isOpen, activeProject?.path) { mutableStateOf(false) }
            Column(
                Modifier
                    .fillMaxSize()
                    .then(if (isVisible && drawerState.isOpen) Modifier.imePadding() else Modifier)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    activeProject?.name ?: stringResource(R.string.project_sidebar_select_project),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    activeProject?.path.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                DsButton(
                    text = stringResource(R.string.workspace_ide_open_project_or_file),
                    onClick = { onOpenFileManager(); coroutineScope.launch { drawerState.close() } },
                    modifier = Modifier.fillMaxWidth()
                )
                if (activeProject != null) {
                    val gitChevronRotation by AppMotion.disclosureRotation(showGit)
                    DsHairlineDivider()
                    DsActionItem(
                        text = { Text("Git") },
                        leadingIcon = { Icon(DsRoundedIcons.Branch, null) },
                        trailingIcon = {
                            Icon(
                                DsRoundedIcons.Right,
                                null,
                                modifier = Modifier.graphicsLayer { rotationZ = gitChevronRotation }
                            )
                        },
                        onClick = { showGit = !showGit }
                    )
                }
                DsMorphingContent(
                    targetState = showGit && activeProject != null,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    direction = { from, to -> if (to && !from) 1 else -1 },
                    label = "ide_drawer_git_morph"
                ) { showingGit ->
                    if (showingGit && activeProject != null) {
                        GitSourceControlView(
                            activeProject = activeProject,
                            isVisible = isVisible,
                            onOpenFileDiff = { filePath, isStaged ->
                                coroutineScope.launch {
                                    val projectPath = activeProject.path
                                    val result = GitApiClient.getDiff(projectPath, filePath, isStaged)
                                    if (result == null) {
                                        AppToastHelper.showToast(diffLoadFailed, ChatToastType.ERROR)
                                        return@launch
                                    }
                                    IdeDaemonManager.openDiffTab(filePath, result.diff, isStaged, diffReviewWorkspace = projectPath)
                                    drawerState.close()
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            allProjects.filter { it.path != activeProject?.path }.take(8).forEach { project ->
                                DsActionItem(
                                    text = { Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    leadingIcon = { Icon(DsRoundedIcons.Folder, null) },
                                    onClick = {
                                        IdeDaemonManager.setActiveProject(project)
                                        onProjectChanged(project.path)
                                        onOpenFileManager()
                                        coroutineScope.launch { drawerState.close() }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class IdeDockCenterMode { NORMAL, MINI, SEARCH }

/**
 * Full-bottom thumb-zone floating dock for the IDE:
 * `[Folder]` + `[< active file >]` (swipeable, tap for open-tabs popup, morphs into find bar) + `[Save | More]`.
 * Scrolling down collapses the side wings and narrows the center pill into a compact `filename · L#` pill.
 */
@Composable
internal fun IdeBottomDock(
    openTabs: List<OpenTab>,
    activeTab: OpenTab?,
    activeTabPath: String?,
    activeProject: ProjectItem?,
    isImageFile: Boolean,
    isSvgFile: Boolean,
    showSvgSource: Boolean,
    onToggleSvgSource: () -> Unit,
    isWordWrap: Boolean,
    onToggleWordWrap: () -> Unit,
    findBarVisible: Boolean,
    findQuery: String,
    onFindQueryChange: (String) -> Unit,
    isCaseSensitive: Boolean,
    onCaseSensitiveChange: (Boolean) -> Unit,
    searchMatchCount: Int,
    currentMatchIndex: Int,
    findFocusRequester: FocusRequester,
    onOpenFindBar: () -> Unit,
    onResetSearchCounts: () -> Unit,
    onCloseFindBar: () -> Unit,
    onCloseTab: (OpenTab) -> Unit,
    currentEditorView: CodeEditorView?,
    onRequestSaveAs: (OpenTab) -> Unit,
    onConflictDetected: (OpenTab) -> Unit,
    onToggleDrawer: () -> Unit,
    dockCollapse: DsScrollDockCollapseState,
    coroutineScope: CoroutineScope,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val isTextFile = activeTab != null && (!isImageFile || (isSvgFile && showSvgSource))
    val isTextEditable = isTextFile && !activeTab.isReadOnly
    val isExternal = activeTab != null && (activeTab.isExternal || activeTab.path.startsWith("content://") || activeTab.path.startsWith("android.resource://"))
    val showSave = isTextEditable && (activeTab.isModified || isExternal)

    var showTabsPopup by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var tabsAnchor by remember { mutableStateOf<IntRect?>(null) }
    var moreAnchor by remember { mutableStateOf<IntRect?>(null) }

    val saveLabel = if (isExternal) stringResource(R.string.ide_screen_save_as) else stringResource(R.string.ide_screen_save_file)
    val moreLabel = stringResource(R.string.ide_screen_more_editor_options)
    val drawerLabel = stringResource(R.string.workspace_ide_open_project_or_file)

    val triggerSave: () -> Unit = {
        if (activeTab != null) {
            if (isExternal) {
                onRequestSaveAs(activeTab)
            } else {
                coroutineScope.launch {
                    val liveBuffer = if (currentEditorView?.currentFilePath() == activeTab.path) {
                        currentEditorView.flushPendingContent()?.also {
                            IdeDaemonManager.updateTabContentImmediate(activeTab.path, it)
                        }
                    } else null
                    val currentContent = liveBuffer
                        ?: IdeDaemonManager.openTabs.value.find { it.path == activeTab.path }?.content
                        ?: activeTab.content
                    val result = IdeApiClient.saveFileDetailed(
                        path = activeTab.path,
                        content = currentContent,
                        expectedHash = activeTab.originalHash,
                        force = false
                    )
                    when (result) {
                        is FileSaveResult.Success -> {
                            IdeDaemonManager.markTabSaved(activeTab.path, result.hash, currentContent)
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_saved), ChatToastType.SUCCESS)
                        }
                        is FileSaveResult.Conflict -> {
                            onConflictDetected(
                                activeTab.copy(
                                    diskConflict = true,
                                    diskContentOnConflict = result.diskContent
                                )
                            )
                        }
                        is FileSaveResult.Error -> {
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, result.message), ChatToastType.ERROR, longDuration = true)
                        }
                    }
                }
            }
        }
    }

    val lockedExpanded = findBarVisible || showTabsPopup || showMoreMenu || activeTab == null
    val collapseProgress by dockCollapse.animatedProgress(lockedExpanded = lockedExpanded)
    val isMini = !lockedExpanded && dockCollapse.collapsed
    val hideWingsProgress by animateFloatAsState(
        targetValue = if (findBarVisible) 1f else collapseProgress,
        animationSpec = AppMotion.Springs.scrollCollapse(AgclioDesign.reducedMotion),
        label = "ide_dock_wings_progress"
    )
    val centerMode = when {
        findBarVisible -> IdeDockCenterMode.SEARCH
        isMini -> IdeDockCenterMode.MINI
        else -> IdeDockCenterMode.NORMAL
    }

    val surfaceBase = dsGroupedCardColor()
    val capsuleColor = dsMaterialCardColor(surfaceBase)
    val capsuleContentColor = dsReadableForeground(surfaceBase, MaterialTheme.colorScheme.onSurface, 3f)

    val stepTab: (Int) -> Unit = { delta ->
        if (openTabs.size > 1 && activeTabPath != null) {
            val idx = openTabs.indexOfFirst { it.path == activeTabPath }
            if (idx >= 0) {
                val nextIdx = (idx + delta + openTabs.size) % openTabs.size
                IdeDaemonManager.setActiveTabPath(openTabs[nextIdx].path)
            }
        }
    }

    var dragOffsetPx by remember { mutableFloatStateOf(0f) }
    val animatedDragOffset by animateFloatAsState(
        targetValue = dragOffsetPx,
        animationSpec = AppMotion.Springs.snappy(AgclioDesign.reducedMotion),
        label = "ide_dock_swipe_offset"
    )
    val swipeCommitPx = with(density) { 42.dp.toPx() }
    val swipeMaxVisualPx = with(density) { 36.dp.toPx() }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
    ) {
        // Left wing: File tree / Project drawer
        if (hideWingsProgress < 0.99f) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .dsDockCollapseLowerLayer(progress = { hideWingsProgress }, slideDistanceDp = 64.dp)
            ) {
                DsTopBarCapsuleSurface(
                    color = capsuleColor,
                    border = null,
                    backdropBase = surfaceBase,
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            role = Role.Button,
                            onClick = onToggleDrawer
                        )
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = DsRoundedIcons.FolderOpen,
                            contentDescription = drawerLabel,
                            tint = capsuleContentColor,
                            modifier = Modifier.size(AgclioDesign.iconSizes.md)
                        )
                    }
                }
            }
        }

        // Center morphing capsule: Normal (swipeable file switcher) / Mini (filename · L#) / Search (in-place Find bar)
        val centerModifier = when (centerMode) {
            IdeDockCenterMode.SEARCH -> Modifier
                .weight(1f)
                .height(46.dp)
            IdeDockCenterMode.MINI -> Modifier
                .height(36.dp)
                .widthIn(min = 120.dp, max = 236.dp)
            IdeDockCenterMode.NORMAL -> Modifier
                .weight(1f, fill = false)
                .widthIn(min = 148.dp, max = 248.dp)
                .height(44.dp)
        }

        DsTopBarCapsuleSurface(
            color = capsuleColor,
            border = null,
            backdropBase = surfaceBase,
            modifier = centerModifier
                .dsReportButtonAnchor { tabsAnchor = it }
                .graphicsLayer {
                    if (centerMode == IdeDockCenterMode.NORMAL && animatedDragOffset != 0f) {
                        translationX = animatedDragOffset
                    }
                }
                .pointerInput(centerMode, openTabs.size, activeTabPath) {
                    if (centerMode == IdeDockCenterMode.NORMAL && openTabs.size > 1) {
                        var accum = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { accum = 0f },
                            onDragCancel = { dragOffsetPx = 0f },
                            onDragEnd = {
                                if (accum <= -swipeCommitPx) {
                                    stepTab(1)
                                } else if (accum >= swipeCommitPx) {
                                    stepTab(-1)
                                }
                                dragOffsetPx = 0f
                            },
                            onHorizontalDrag = { _, dragAmount ->
                                accum += dragAmount
                                dragOffsetPx = (accum * 0.42f).coerceIn(-swipeMaxVisualPx, swipeMaxVisualPx)
                            }
                        )
                    }
                }
        ) {
            DsMorphingContent(
                targetState = centerMode,
                modifier = Modifier.fillMaxSize(),
                label = "ide_bottom_dock_center_morph"
            ) { mode ->
                when (mode) {
                    IdeDockCenterMode.SEARCH -> {
                        IdeBottomSearchCapsuleContent(
                            findQuery = findQuery,
                            onFindQueryChange = onFindQueryChange,
                            isCaseSensitive = isCaseSensitive,
                            onCaseSensitiveChange = onCaseSensitiveChange,
                            searchMatchCount = searchMatchCount,
                            currentMatchIndex = currentMatchIndex,
                            findFocusRequester = findFocusRequester,
                            currentEditorView = currentEditorView,
                            onResetSearchCounts = onResetSearchCounts,
                            onClose = {
                                onCloseFindBar()
                                keyboardController?.hide()
                            }
                        )
                    }
                    IdeDockCenterMode.MINI -> {
                        val lineNo = currentEditorView?.editorBookmark?.line
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable(role = Role.Button) { dockCollapse.expand() }
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                        ) {
                            if (activeTab?.isModified == true) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary)
                                )
                            }
                            Text(
                                text = activeTab?.name ?: activeProject?.name ?: drawerLabel,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = capsuleContentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (lineNo != null) {
                                Text(
                                    text = "L$lineNo",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = capsuleContentColor.copy(alpha = 0.62f),
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    IdeDockCenterMode.NORMAL -> {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = if (openTabs.size > 1) 4.dp else 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)
                        ) {
                            if (openTabs.size > 1) {
                                DsIconButton(
                                    icon = DsRoundedIcons.Left,
                                    label = stringResource(R.string.ide_screen_previous_match),
                                    onClick = { stepTab(-1) },
                                    modifier = Modifier.size(30.dp),
                                    tint = capsuleContentColor.copy(alpha = 0.78f),
                                    iconSize = 16.dp
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) {
                                        if (openTabs.isNotEmpty()) {
                                            showMoreMenu = false
                                            showTabsPopup = !showTabsPopup
                                        } else {
                                            onToggleDrawer()
                                        }
                                    }
                                    .padding(horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
                            ) {
                                if (activeTab?.isDiff == true) {
                                    Icon(
                                        imageVector = DsRoundedIcons.Diff,
                                        contentDescription = null,
                                        tint = AppColors.current.editorInfoText,
                                        modifier = Modifier.size(13.dp)
                                    )
                                } else if (activeTab?.isReadOnly == true) {
                                    Icon(
                                        imageVector = DsRoundedIcons.Lock,
                                        contentDescription = stringResource(R.string.ide_screen_read_only),
                                        tint = AppColors.current.warning.copy(alpha = 0.85f),
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                                Text(
                                    text = activeTab?.name ?: activeProject?.name ?: drawerLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = capsuleContentColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (activeTab?.isModified == true) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.5.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary)
                                    )
                                }
                                if (openTabs.size > 1) {
                                    Text(
                                        text = "${openTabs.size}",
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = capsuleContentColor.copy(alpha = 0.6f),
                                        maxLines = 1
                                    )
                                }
                            }
                            if (openTabs.size > 1) {
                                DsIconButton(
                                    icon = DsRoundedIcons.Right,
                                    label = stringResource(R.string.ide_screen_next_match),
                                    onClick = { stepTab(1) },
                                    modifier = Modifier.size(30.dp),
                                    tint = capsuleContentColor.copy(alpha = 0.78f),
                                    iconSize = 16.dp
                                )
                            }
                        }
                    }
                }
            }
        }

        // Right wing: Save (when modified) + More menu (Find / Word Wrap / SVG)
        if (hideWingsProgress < 0.99f && (isTextFile || showSave)) {
            Box(
                modifier = Modifier
                    .height(44.dp)
                    .dsReportButtonAnchor { moreAnchor = it }
                    .dsDockCollapseLowerLayer(progress = { hideWingsProgress }, slideDistanceDp = 64.dp)
            ) {
                DsTopBarCapsuleSurface(
                    color = capsuleColor,
                    border = null,
                    backdropBase = surfaceBase,
                    modifier = Modifier.height(44.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = if (showSave && isTextFile) 4.dp else 0.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (showSave) {
                            Box(
                                modifier = Modifier
                                    .size(if (isTextFile) 38.dp else 44.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button, onClick = triggerSave),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Save,
                                    contentDescription = saveLabel,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(AgclioDesign.iconSizes.md)
                                )
                            }
                        }
                        if (isTextFile) {
                            Box(
                                modifier = Modifier
                                    .size(if (showSave) 38.dp else 44.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) {
                                        showTabsPopup = false
                                        showMoreMenu = !showMoreMenu
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.More,
                                    contentDescription = moreLabel,
                                    tint = capsuleContentColor,
                                    modifier = Modifier.size(AgclioDesign.iconSizes.md)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Open-tabs popup anchored above the center pill
    val resolvedTabsAnchor = tabsAnchor
    if (showTabsPopup && resolvedTabsAnchor != null && openTabs.isNotEmpty()) {
        DsButtonAnchoredPopup(
            anchor = resolvedTabsAnchor,
            onDismissRequest = { showTabsPopup = false },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(min = 220.dp, max = 300.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                openTabs.forEach { tab ->
                    val isSelected = tab.path == activeTabPath
                    DsActionItem(
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = tab.name,
                                    fontSize = 13.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (tab.isModified) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.5.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary)
                                    )
                                }
                            }
                        },
                        leadingIcon = when {
                            tab.isDiff -> ({
                                Icon(
                                    imageVector = DsRoundedIcons.Diff,
                                    contentDescription = null,
                                    tint = AppColors.current.editorInfoText,
                                    modifier = Modifier.size(16.dp)
                                )
                            })
                            tab.isReadOnly -> ({
                                Icon(
                                    imageVector = DsRoundedIcons.Lock,
                                    contentDescription = stringResource(R.string.ide_screen_read_only),
                                    tint = AppColors.current.warning.copy(alpha = 0.85f),
                                    modifier = Modifier.size(15.dp)
                                )
                            })
                            else -> null
                        },
                        trailingIcon = {
                            DsIconButton(
                                icon = DsRoundedIcons.Close,
                                label = stringResource(R.string.floating_terminal_inspector_close_tab),
                                onClick = {
                                    onCloseTab(tab)
                                    if (openTabs.size <= 1) showTabsPopup = false
                                },
                                modifier = Modifier.size(28.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                                iconSize = 14.dp
                            )
                        },
                        selected = isSelected,
                        onClick = {
                            IdeDaemonManager.setActiveTabPath(tab.path)
                            showTabsPopup = false
                        }
                    )
                }
            }
        }
    }

    // More options popup anchored above the right wing
    val resolvedMoreAnchor = moreAnchor
    if (showMoreMenu && resolvedMoreAnchor != null) {
        DsButtonAnchoredPopup(
            anchor = resolvedMoreAnchor,
            onDismissRequest = { showMoreMenu = false },
            horizontalAlignment = Alignment.End
        ) {
            Column(modifier = Modifier.widthIn(min = 184.dp, max = 240.dp)) {
                DsActionItem(
                    text = { Text(stringResource(R.string.ide_screen_find_in_file), fontSize = 13.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        showMoreMenu = false
                        onOpenFindBar()
                    }
                )
                DsActionItem(
                    text = { Text(stringResource(R.string.ide_screen_word_wrap), fontSize = 13.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.WrapText,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    selected = isWordWrap,
                    onClick = {
                        onToggleWordWrap()
                        showMoreMenu = false
                    }
                )
                if (isSvgFile) {
                    DsActionItem(
                        text = {
                            Text(
                                text = if (showSvgSource) stringResource(R.string.ide_screen_preview_svg_graphic) else stringResource(R.string.ide_screen_edit_svg_xml_source),
                                fontSize = 13.sp
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = if (showSvgSource) DsRoundedIcons.Image else DsRoundedIcons.Code,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            showMoreMenu = false
                            onToggleSvgSource()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun IdeBottomSearchCapsuleContent(
    findQuery: String,
    onFindQueryChange: (String) -> Unit,
    isCaseSensitive: Boolean,
    onCaseSensitiveChange: (Boolean) -> Unit,
    searchMatchCount: Int,
    currentMatchIndex: Int,
    findFocusRequester: FocusRequester,
    currentEditorView: CodeEditorView?,
    onResetSearchCounts: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val composeView = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        currentEditorView?.editor?.clearFocus()
        currentEditorView?.clearFocus()
        composeView.requestFocus()
        for (i in 0 until 5) {
            delay(50)
            try {
                findFocusRequester.requestFocus()
                keyboardController?.show()
                break
            } catch (_: Exception) {}
        }
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(composeView, InputMethodManager.SHOW_IMPLICIT)
        } catch (_: Exception) {}
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        DsCompactSearchField(
            value = findQuery,
            onValueChange = { newQuery ->
                onFindQueryChange(newQuery)
                currentEditorView?.search(newQuery, isCaseSensitive)
            },
            placeholder = stringResource(R.string.ide_screen_find_in_file_2),
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.weight(1f),
            inputModifier = Modifier.focusRequester(findFocusRequester),
            onRequestFocus = {
                findFocusRequester.requestFocus()
                keyboardController?.show()
            },
            onClear = {
                onFindQueryChange("")
                currentEditorView?.stopSearch()
                onResetSearchCounts()
            },
            onSearch = { currentEditorView?.findNext() },
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            textColor = AppColors.current.editorText,
            mutedColor = AppColors.current.editorMuted,
            cursorColor = AppColors.current.editorText,
            textStyle = TextStyle(fontSize = 13.sp, fontFamily = FontFamily.Monospace)
        )

        if (findQuery.isNotEmpty()) {
            val matchText = if (searchMatchCount > 0) {
                "${if (currentMatchIndex >= 0) currentMatchIndex + 1 else 0}/$searchMatchCount"
            } else {
                stringResource(R.string.ide_screen_no_matches)
            }
            Text(
                text = matchText,
                color = if (searchMatchCount > 0) AppColors.current.editorMuted else AppColors.current.danger,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 3.dp)
            )
        }

        DsIconButton(
            icon = DsRoundedIcons.Up,
            label = stringResource(R.string.ide_screen_previous_match),
            onClick = { currentEditorView?.findPrevious() },
            modifier = Modifier.size(30.dp),
            tint = if (searchMatchCount > 0) AppColors.current.editorText else AppColors.current.editorMuted.copy(alpha = 0.5f),
            iconSize = 17.dp,
            enabled = searchMatchCount > 0
        )

        DsIconButton(
            icon = DsRoundedIcons.Down,
            label = stringResource(R.string.ide_screen_next_match),
            onClick = { currentEditorView?.findNext() },
            modifier = Modifier.size(30.dp),
            tint = if (searchMatchCount > 0) AppColors.current.editorText else AppColors.current.editorMuted.copy(alpha = 0.5f),
            iconSize = 17.dp,
            enabled = searchMatchCount > 0
        )

        DsIconButton(
            icon = DsRoundedIcons.CaseSensitive,
            label = stringResource(R.string.ide_screen_match_case),
            onClick = {
                val newCase = !isCaseSensitive
                onCaseSensitiveChange(newCase)
                currentEditorView?.search(findQuery, newCase)
            },
            modifier = Modifier.size(30.dp).semantics { selected = isCaseSensitive },
            tint = if (isCaseSensitive) AppColors.current.editorInfoText else AppColors.current.editorMuted,
            iconSize = 18.dp
        )

        DsIconButton(
            icon = DsRoundedIcons.Close,
            label = stringResource(R.string.ide_screen_close_find),
            onClick = onClose,
            modifier = Modifier.size(30.dp),
            tint = AppColors.current.editorMuted,
            iconSize = DsRoundedIcons.fileTreeSize
        )
    }
}
