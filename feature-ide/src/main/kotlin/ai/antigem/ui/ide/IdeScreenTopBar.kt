package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.FileSaveResult
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.OpenTab
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.ide.RunConfigManager
import ai.antigem.data.ide.RunConfiguration
import ai.antigem.data.run.RunTemplate
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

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
    ai.antigem.theme.DarkWorkspaceTheme {
        ModalDrawerSheet(
            drawerState = drawerState,
            drawerContainerColor = ai.antigem.theme.AppColors.editorPanel,
            drawerContentColor = ai.antigem.theme.AppColors.editorText,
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
                if (!showGit) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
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
                if (activeProject != null) {
                    DsHairlineDivider()
                    DsActionItem(
                        text = { Text("Git") },
                        leadingIcon = { Icon(DsRoundedIcons.Branch, null) },
                        trailingIcon = { Icon(if (showGit) DsRoundedIcons.Up else DsRoundedIcons.Down, null) },
                        onClick = { showGit = !showGit }
                    )
                    if (showGit) {
                        GitSourceControlView(
                            activeProject = activeProject,
                            isVisible = isVisible,
                            onOpenFileDiff = { filePath, isStaged ->
                                coroutineScope.launch {
                                    val projectPath = activeProject.path
                                    val result = GitApiClient.getDiff(projectPath, filePath, isStaged)
                                    IdeDaemonManager.openDiffTab(filePath, result?.diff.orEmpty(), isStaged)
                                    drawerState.close()
                                }
                            },
                            modifier = Modifier.fillMaxWidth().weight(1f)
                        )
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
    activeTabPath: String?,
    isImageFile: Boolean,
    isSvgFile: Boolean,
    showSvgSource: Boolean,
    onToggleSvgSource: () -> Unit,
    isWordWrap: Boolean,
    onToggleWordWrap: () -> Unit,
    onOpenFindBar: () -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    currentEditorView: CodeEditorView?,
    selectedProfileName: String?,
    onSelectProfileName: (String?) -> Unit,
    runConfigurations: List<RunConfiguration>,
    suggestedRuns: List<Pair<String, RunTemplate>>,
    showRunMenu: Boolean,
    onShowRunMenuChange: (Boolean) -> Unit,
    onRefreshRunConfigurations: () -> Unit,
    onExecuteRun: (RunConfiguration) -> Unit,
    onShowAddProfileDialog: () -> Unit,
    onRequestSaveAs: (OpenTab) -> Unit,
    onConflictDetected: (OpenTab) -> Unit,
    onToggleDrawer: () -> Unit,
    onNavigateToChat: () -> Unit,
    coroutineScope: CoroutineScope
) {
    val context = LocalContext.current

    DsWorkspaceTopBar(
        navigationIcon = {
            DsCircleIconButton(
                icon = DsRoundedIcons.FolderOpen,
                contentDescription = stringResource(R.string.workspace_ide_open_project_or_file),
                onClick = onToggleDrawer,
                size = AgclioDesign.sizes.topBarCircleButton,
                iconSize = DsRoundedIcons.toolbarSize,
                contentColor = MaterialTheme.colorScheme.onSurface
            )
        },
        title = {
            Text(
                text = activeTab?.name ?: activeProject?.name ?: stringResource(R.string.workspace_ide_open_project_or_file),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                softWrap = false
            )
        },
        actions = {
            val isTextFile = activeTab != null && (!isImageFile || (isSvgFile && showSvgSource))
            val isTextEditable = isTextFile && !activeTab.isReadOnly
            var showMoreOptionsMenu by remember { mutableStateOf(false) }

            // Three-Dot More Options Menu (Word Wrap, Find in file, SVG toggle)
            if (isTextFile) {
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.More,
                        label = stringResource(R.string.ide_screen_more_editor_options),
                        onClick = { showMoreOptionsMenu = true },
                        modifier = Modifier.size(36.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                        iconSize = DsRoundedIcons.toolbarSize
                    )

                    DsAnchoredPopup(
                        expanded = showMoreOptionsMenu,
                        onDismissRequest = { showMoreOptionsMenu = false }
                    ) {
                        // Word Wrap with Checkbox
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

                        // Find / Search in File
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

                        // SVG Source / Graphic Preview Toggle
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
            }

            // Undo & Redo Buttons
            if (isTextFile) {
                DsIconButton(
                    icon = DsRoundedIcons.Undo,
                    label = stringResource(R.string.browser_screen_undo),
                    onClick = { currentEditorView?.undo() },
                    modifier = Modifier.size(36.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                    iconSize = DsRoundedIcons.toolbarSize,
                    enabled = canUndo && isTextEditable
                )

                DsIconButton(
                    icon = DsRoundedIcons.Redo,
                    label = stringResource(R.string.ide_screen_redo),
                    onClick = { currentEditorView?.redo() },
                    modifier = Modifier.size(36.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                    iconSize = DsRoundedIcons.toolbarSize,
                    enabled = canRedo && isTextEditable
                )
            }

            // Save Button
            if (activeTab != null && !activeTab.isReadOnly && (!isImageFile || (isSvgFile && showSvgSource))) {
                val isExternal = activeTab.isExternal || activeTab.path.startsWith("content://") || activeTab.path.startsWith("android.resource://")
                DsIconButton(
                    icon = DsRoundedIcons.Save,
                    label = if (isExternal) stringResource(R.string.ide_screen_save_as) else stringResource(R.string.ide_screen_save_file),
                    onClick = {
                        if (isExternal) {
                            // Externally opened file has no location on the daemon server filesystem yet -> prompt where to save
                            onRequestSaveAs(activeTab)
                        } else {
                            // Normal project/workspace file -> direct save to its server path
                            coroutineScope.launch {
                                val currentContent = currentEditorView?.getText() ?: activeTab.content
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
                    },
                    enabled = activeTab.isModified || isExternal,
                    modifier = Modifier.size(36.dp),
                    tint = if (activeTab.isModified || isExternal) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                    iconSize = DsRoundedIcons.toolbarSize
                )
            }

            // Run Action Split Button & Dropdown Menu
            Box {
                val isCustomMode = selectedProfileName != null
                val customProfile = if (isCustomMode) runConfigurations.find { it.name == selectedProfileName } else null

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(AgclioDesign.radii.md))
                        .background(dsSoftSelectedFill())
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        DsIconButton(
                            icon = DsRoundedIcons.Play,
                            label = if (isCustomMode) stringResource(R.string.ide_screen_run_profile, selectedProfileName.toString()) else stringResource(R.string.ide_screen_run_active_file),
                            onClick = {
                                if (isCustomMode && customProfile != null) {
                                    onExecuteRun(customProfile)
                                } else {
                                    val activePath = activeTabPath
                                    val projectPath = activeProject?.path ?: ""
                                    if (!activePath.isNullOrBlank()) {
                                        if (RunConfigManager.hasDefaultRunnerForFile(activePath)) {
                                            val runner = RunConfigManager.getDefaultRunnerForFile(activePath, projectPath)
                                            if (runner != null) {
                                                onExecuteRun(runner)
                                            } else {
                                                onShowAddProfileDialog()
                                            }
                                        } else {
                                            val ext = File(activePath).extension
                                            AppToastHelper.showToast(context.getString(R.string.ide_screen_no_default_runner, ext))
                                            onShowAddProfileDialog()
                                        }
                                    } else {
                                        AppToastHelper.showToast(context.getString(R.string.ide_screen_open_file_or_run_profile))
                                    }
                                }
                            },
                            modifier = Modifier.size(34.dp),
                            tint = MaterialTheme.colorScheme.onSurface,
                            iconSize = DsRoundedIcons.toolbarSize
                        )
                        if (isCustomMode) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 5.dp, end = 4.dp)
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                    }

                    DsIconButton(
                        icon = DsRoundedIcons.Down,
                        label = stringResource(R.string.ide_screen_run_configurations),
                        onClick = {
                            onRefreshRunConfigurations()
                            onShowRunMenuChange(true)
                        },
                        modifier = Modifier
                            .size(22.dp)
                            .padding(end = 4.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        iconSize = 18.dp
                    )
                }

                DsAnchoredPopup(
                    expanded = showRunMenu,
                    onDismissRequest = { onShowRunMenuChange(false) }
                ) {
                    val activePath = activeTabPath
                    val activeFile = activePath?.let { File(it) }
                    val isAutoMode = selectedProfileName == null

                    // Mode 1: Auto (Active Tab File)
                    DsActionItem(
                        text = {
                            Column {
                                Text(
                                    text = stringResource(R.string.ide_screen_auto_run_active_file),
                                    fontWeight = if (isAutoMode) FontWeight.Bold else FontWeight.Normal,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = if (activeFile != null) activeFile.name else stringResource(R.string.ide_screen_no_file_open),
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Play,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        selected = isAutoMode,
                        onClick = {
                            onShowRunMenuChange(false)
                            onSelectProfileName(null)
                            if (activePath != null) {
                                if (RunConfigManager.hasDefaultRunnerForFile(activePath)) {
                                    val runner = RunConfigManager.getDefaultRunnerForFile(activePath, activeProject?.path)
                                    if (runner != null) onExecuteRun(runner)
                                } else {
                                    val ext = File(activePath).extension
                                    AppToastHelper.showToast(context.getString(R.string.ide_screen_no_default_runner, ext))
                                    onShowAddProfileDialog()
                                }
                            } else {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_open_file_to_run))
                            }
                        }
                    )

                    DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))

                    // Mode 2: Project Configurations (Custom Mode)
                    Text(
                        text = stringResource(R.string.ide_screen_project_profiles_custom_mode),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )

                    if (runConfigurations.isNotEmpty()) {
                        runConfigurations.forEach { profile ->
                            val isSelected = selectedProfileName == profile.name
                            DsActionItem(
                                text = {
                                    Column {
                                        Text(
                                            text = profile.name,
                                            fontSize = 13.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                        )
                                        val desc = profile.command ?: ""
                                        if (desc.isNotBlank()) {
                                            Text(
                                                text = desc,
                                                fontSize = 10.5.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = DsRoundedIcons.Appearance,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                selected = isSelected,
                                onClick = {
                                    onShowRunMenuChange(false)
                                    onSelectProfileName(profile.name)
                                    onExecuteRun(profile)
                                }
                            )
                        }
                    } else {
                        DsActionItem(
                            text = {
                                Text(
                                    stringResource(R.string.ide_screen_no_custom_profiles_configured),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                )
                            },
                            enabled = false,
                            onClick = {}
                        )
                    }

                    if (suggestedRuns.isNotEmpty()) {
                        DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            text = stringResource(R.string.ide_screen_suggested_for_this_project),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                        suggestedRuns.take(8).forEach { (kind, template) ->
                            DsActionItem(
                                text = {
                                    Column {
                                        Text(template.name, fontSize = 13.sp)
                                        Text(
                                            text = "$kind · ${template.command}",
                                            fontSize = 10.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                },
                                leadingIcon = {
                                    Icon(DsRoundedIcons.AutoFix, contentDescription = null, modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    onShowRunMenuChange(false)
                                    // a sub-folder of the project (React Native's android/) is relative to the project
                                    onExecuteRun(template.toConfig().copy(cwd = template.cwd?.let { "\${workspaceFolder}/$it" } ?: "\${workspaceFolder}"))
                                }
                            )
                        }
                    }

                    DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))

                    DsActionItem(
                        text = { Text(stringResource(R.string.ide_screen_open_run_screen), fontSize = 13.sp) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Play, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        onClick = {
                            onShowRunMenuChange(false)
                            ai.antigem.data.run.RunPanel.show(folder = activeProject?.path)
                        }
                    )

                    DsActionItem(
                        text = { Text(stringResource(R.string.ide_screen_add_run_configuration), fontSize = 13.sp) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        onClick = {
                            onShowRunMenuChange(false)
                            val projectPath = activeProject?.path ?: ""
                            if (projectPath.isBlank()) {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_open_project_folder_first))
                            } else {
                                onShowAddProfileDialog()
                            }
                        }
                    )

                    DsActionItem(
                        text = { Text(stringResource(R.string.ide_screen_edit_run_json_in_editor), fontSize = 13.sp) },
                        leadingIcon = {
                            Icon(DsRoundedIcons.Code, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        onClick = {
                            onShowRunMenuChange(false)
                            val projectPath = activeProject?.path ?: ""
                            if (projectPath.isBlank()) {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_open_project_folder_first))
                            } else {
                                val file = RunConfigManager.getOrCreateLaunchJson(projectPath, activeTabPath)
                                val content = try { file.readText() } catch (_: Exception) { "{}" }
                                IdeDaemonManager.openOrSelectTab(file.absolutePath, "run.json", content)
                            }
                        }
                    )
                }
            }

            // AI Chat Drawer Toggle Button
            DsIconButton(
                icon = DsRoundedIcons.Agent,
                label = stringResource(R.string.ide_screen_ai_chat),
                onClick = onNavigateToChat,
                modifier = Modifier.size(36.dp),
                tint = MaterialTheme.colorScheme.primary,
                iconSize = DsRoundedIcons.toolbarSize
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    )
}
