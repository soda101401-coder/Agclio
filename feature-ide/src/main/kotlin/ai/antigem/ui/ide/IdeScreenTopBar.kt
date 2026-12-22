package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.FileSaveResult
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.OpenTab
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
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
    ai.antigem.theme.DarkWorkspaceTheme {
        ModalDrawerSheet(
            drawerState = drawerState,
            drawerContainerColor = ai.antigem.theme.AppColors.current.editorPanel,
            drawerContentColor = ai.antigem.theme.AppColors.current.editorText,
            modifier = Modifier.width(300.dp)
        ) {
            // One shared file explorer; Git is loaded only when explicitly requested.
            var showGit by remember(drawerState.isOpen, activeProject?.path) { mutableStateOf(false) }
            Column(
                Modifier
                    .fillMaxSize()
                    .imePadding()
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IdeScreenTopBar(
    activeTab: OpenTab?,
    activeProject: ProjectItem?,
    hasMultipleTabs: Boolean = false,
    isImageFile: Boolean,
    isSvgFile: Boolean,
    showSvgSource: Boolean,
    onToggleSvgSource: () -> Unit,
    isWordWrap: Boolean,
    onToggleWordWrap: () -> Unit,
    onOpenFindBar: () -> Unit,
    currentEditorView: CodeEditorView?,
    onRequestSaveAs: (OpenTab) -> Unit,
    onConflictDetected: (OpenTab) -> Unit,
    onToggleDrawer: () -> Unit,
    coroutineScope: CoroutineScope
) {
    val context = LocalContext.current

    val isTextFile = activeTab != null && (!isImageFile || (isSvgFile && showSvgSource))
    val isTextEditable = isTextFile && !activeTab.isReadOnly
    val isExternal = activeTab != null && (activeTab.isExternal || activeTab.path.startsWith("content://") || activeTab.path.startsWith("android.resource://"))
    val showSave = isTextEditable && (activeTab.isModified || isExternal)
    var showMoreOptionsMenu by remember { mutableStateOf(false) }

    val pillBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    )
    val saveLabel = if (isExternal) stringResource(R.string.ide_screen_save_as) else stringResource(R.string.ide_screen_save_file)
    val moreLabel = stringResource(R.string.ide_screen_more_editor_options)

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

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(
                WindowInsets.systemBars.union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
            .defaultMinSize(minHeight = AgclioDesign.sizes.listRow)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
    ) {
        DsCircleIconButton(
            icon = DsRoundedIcons.FolderOpen,
            contentDescription = stringResource(R.string.workspace_ide_open_project_or_file),
            onClick = onToggleDrawer,
            size = AgclioDesign.sizes.topBarCircleButton,
            iconSize = DsRoundedIcons.toolbarSize,
            containerColor = dsGroupedCardColor(),
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = pillBorder,
            separatedSurface = true,
        )
        Row(
            modifier = Modifier
                .weight(1f)
                .height(AgclioDesign.sizes.topBarCircleButton)
                .padding(horizontal = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = if (hasMultipleTabs) {
                    activeProject?.name ?: activeTab?.name ?: stringResource(R.string.workspace_ide_open_project_or_file)
                } else {
                    activeTab?.name ?: activeProject?.name ?: stringResource(R.string.workspace_ide_open_project_or_file)
                },
                style = AgclioDesign.typography.pageTitle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                softWrap = false,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (!hasMultipleTabs && activeTab?.isModified == true) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        }
        val rightActions = buildList {
            if (showSave) {
                add(
                    DsTopBarCapsuleAction(
                        icon = DsRoundedIcons.Save,
                        contentDescription = saveLabel,
                        onClick = triggerSave,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                )
            }
            if (isTextFile) {
                add(
                    DsTopBarCapsuleAction(
                        icon = DsRoundedIcons.More,
                        contentDescription = moreLabel,
                        onClick = { showMoreOptionsMenu = true },
                        menuExpanded = showMoreOptionsMenu,
                        menuContent = {
                            DsAnchoredPopup(
                                expanded = showMoreOptionsMenu,
                                onDismissRequest = { showMoreOptionsMenu = false }
                            ) {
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
                                        showMoreOptionsMenu = false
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
                                    trailingIcon = {
                                        DsCheckbox(
                                            checked = isWordWrap,
                                            onCheckedChange = null
                                        )
                                    },
                                    onClick = onToggleWordWrap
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
                                            showMoreOptionsMenu = false
                                            onToggleSvgSource()
                                        }
                                    )
                                }
                            }
                        }
                    )
                )
            }
        }
        if (rightActions.isNotEmpty()) {
            DsTopBarActionCapsule(actions = rightActions)
        }
    }
}
