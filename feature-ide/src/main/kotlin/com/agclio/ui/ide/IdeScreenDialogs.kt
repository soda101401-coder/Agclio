package com.agclio.ui.ide

import com.agclio.core.resources.R
import com.agclio.data.daemon.FileSaveResult
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.daemon.OpenTab
import com.agclio.data.daemon.ProjectItem
import com.agclio.data.ide.RunConfigManager
import com.agclio.data.ide.RunConfiguration
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsCompactSearchField
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun IdeScreenDialogs(
    tabToClose: OpenTab?,
    onDismissTabToClose: () -> Unit,
    onRequestSaveAsForClose: (OpenTab) -> Unit,
    conflictDialogTab: OpenTab?,
    onConflictDialogTabChange: (OpenTab?) -> Unit,
    showFileManager: Boolean,
    onDismissFileManager: () -> Unit,
    saveAsDialogTab: OpenTab?,
    closeAfterSaveAs: Boolean,
    onClearSaveAsDialog: () -> Unit,
    binaryWarningDialog: BinaryWarningTab?,
    onDismissBinaryWarning: () -> Unit,
    showAddProfileDialog: Boolean,
    onDismissAddProfileDialog: () -> Unit,
    activeProject: ProjectItem?,
    activeTabPath: String?,
    currentEditorView: CodeEditorView?,
    drawerState: DrawerState,
    coroutineScope: CoroutineScope,
    onProjectChanged: (String) -> Unit,
    onRefreshProjects: () -> Unit,
    onSelectProfileName: (String) -> Unit
) {
    val context = LocalContext.current

    // Unsaved Tab Close Confirmation Dialog
    if (tabToClose != null) {
        val closingTarget = tabToClose
        DsConfirmDialog(
            title = stringResource(R.string.ide_screen_unsaved_changes),
            message = stringResource(R.string.ide_screen_do_you_want_to_save_the_changes, closingTarget.name.toString()),
            confirmLabel = stringResource(R.string.ide_screen_save_close),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val target = tabToClose
                onDismissTabToClose()
                if (target.isExternal) {
                    onRequestSaveAsForClose(target)
                    return@DsConfirmDialog
                }
                coroutineScope.launch {
                    val liveContent = if (currentEditorView?.currentFilePath() == target.path) {
                        currentEditorView.flushPendingContent()?.also {
                            IdeDaemonManager.updateTabContentImmediate(target.path, it)
                        }
                    } else null
                    val contentToSave = liveContent
                        ?: IdeDaemonManager.openTabs.value.find { it.path == target.path }?.content
                        ?: target.content
                    val res = IdeApiClient.saveFileDetailed(
                        path = target.path,
                        content = contentToSave,
                        expectedHash = target.originalHash,
                        force = false
                    )
                    if (res is FileSaveResult.Success) {
                        IdeDaemonManager.markTabSaved(target.path, res.hash, contentToSave)
                        val latest = IdeDaemonManager.openTabs.value.find { it.path == target.path }
                        if (latest?.isModified != true) {
                            IdeDaemonManager.closeTab(target.path)
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_saved_and_closed), ChatToastType.SUCCESS)
                        } else {
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_saved), ChatToastType.SUCCESS)
                        }
                    } else if (res is FileSaveResult.Conflict) {
                        onConflictDialogTabChange(target.copy(diskConflict = true, diskContentOnConflict = res.diskContent))
                    } else {
                        AppToastHelper.showToast(context.getString(R.string.ide_screen_failed_save_file), ChatToastType.ERROR)
                    }
                }
            },
            onDismiss = onDismissTabToClose
        ) {
            DsButton(
                text = stringResource(R.string.ide_screen_don_t_save),
                onClick = {
                    val target = tabToClose
                    onDismissTabToClose()
                    IdeDaemonManager.closeTab(target.path)
                },
                kind = DsButtonKind.TEXT,
                contentColor = com.agclio.theme.AppColors.current.danger,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // External Conflict Resolution Dialog
    if (conflictDialogTab != null) {
        val conflictingTarget = conflictDialogTab
        DsConfirmDialog(
            title = stringResource(R.string.ide_screen_file_conflict_detected),
            message = stringResource(R.string.ide_screen_the_file_has_been_modified_on_disk, conflictingTarget.name.toString()),
            confirmLabel = stringResource(R.string.ide_screen_overwrite_disk_keep_mine),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                val target = conflictDialogTab
                onConflictDialogTabChange(null)
                coroutineScope.launch {
                    val liveContent = if (currentEditorView?.currentFilePath() == target.path) {
                        currentEditorView.flushPendingContent()?.also {
                            IdeDaemonManager.updateTabContentImmediate(target.path, it)
                        }
                    } else null
                    val contentToSave = liveContent
                        ?: IdeDaemonManager.openTabs.value.find { it.path == target.path }?.content
                        ?: target.content
                    val res = IdeApiClient.saveFileDetailed(
                        path = target.path,
                        content = contentToSave,
                        force = true
                    )
                    if (res is FileSaveResult.Success) {
                        IdeDaemonManager.markTabSaved(target.path, res.hash, contentToSave)
                        AppToastHelper.showToast(context.getString(R.string.ide_screen_saved_overwritten), ChatToastType.SUCCESS)
                    } else {
                        AppToastHelper.showToast(context.getString(R.string.ide_screen_failed_overwrite_disk), ChatToastType.ERROR)
                    }
                }
            },
            onDismiss = { onConflictDialogTabChange(null) }
        ) {
            Text(
                stringResource(R.string.ide_screen_choose_whether_to_overwrite_the_disk_version),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DsButton(
                text = stringResource(R.string.ide_screen_revert_to_disk),
                onClick = {
                    val target = conflictDialogTab
                    onConflictDialogTabChange(null)
                    IdeDaemonManager.resolveTabConflict(target.path, keepMine = false)
                    AppToastHelper.showToast(context.getString(R.string.ide_screen_reverted_to_disk), ChatToastType.SUCCESS)
                },
                kind = DsButtonKind.TEXT,
                contentColor = com.agclio.theme.AppColors.current.danger,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // Full-Screen File Manager & Project Selector Dialog
    if (showFileManager) {
        val initialBrowsePath = remember(activeProject?.path) {
            val p = activeProject?.path
            if (!p.isNullOrBlank()) {
                p
            } else com.agclio.data.local.LocalEnvironmentManager.localProjectsBrowsePath(context) ?: "~"
        }
        val initialBrowseSide = remember(initialBrowsePath) {
            if (!com.agclio.data.preferences.AuthPreferences.currentRemoteMode &&
                (initialBrowsePath.startsWith("/storage/") || initialBrowsePath == "/sdcard" || initialBrowsePath.startsWith("/sdcard/"))
            ) com.agclio.data.files.ExplorerSide.PHONE else com.agclio.data.files.ExplorerSide.BRIDGE
        }
        com.agclio.ui.files.FileExplorerDialog(
            stateKey = "ide_projects",
            initialPath = initialBrowsePath,
            title = stringResource(R.string.workspace_ide_open_project_or_file),
            confirmLabel = "作为项目打开",
            allowPhoneTab = true,
            initialSide = initialBrowseSide,
            onConfirmFolder = { folder ->
                onDismissFileManager()
                val proj = ProjectItem(java.io.File(folder).name.ifBlank { folder }, folder)
                IdeDaemonManager.setActiveProject(proj, register = true)
                onProjectChanged(proj.path)
                onRefreshProjects()
            },
            onOpenFolderInIde = { folder ->
                onDismissFileManager()
                val proj = ProjectItem(java.io.File(folder).name.ifBlank { folder }, folder)
                IdeDaemonManager.setActiveProject(proj, register = true)
                onProjectChanged(proj.path)
                onRefreshProjects()
            },
            onProjectCreated = { proj ->
                onDismissFileManager()
                IdeDaemonManager.setActiveProject(proj)
                onProjectChanged(proj.path)
                onRefreshProjects()
            },
            onOpenedInIde = onDismissFileManager,
            onDismiss = onDismissFileManager
        )
    }

    // Save As File Manager Dialog (e.g. for externally opened files or save-as)
    saveAsDialogTab?.let { tabToSave ->
        val initialSavePath = remember(activeProject?.path) {
            activeProject?.path?.takeIf { it.isNotBlank() } ?: "~"
        }
        com.agclio.ui.files.FileExplorerDialog(
            stateKey = "ide_save_as",
            initialPath = initialSavePath,
            title = stringResource(R.string.workspace_ide_save_as, tabToSave.name),
            saveFileName = tabToSave.name,
            onSave = { folderPath, fileName, _ ->
                val cleanFolder = folderPath.trim().trimEnd('/')
                val cleanFileName = fileName.trim().trimStart('/').trimEnd('/').ifBlank { "file.txt" }
                val fullPath = if (cleanFolder.isBlank() || cleanFolder == "~") {
                    cleanFileName
                } else {
                    "$cleanFolder/$cleanFileName"
                }
                // A background source or destination may still have a pending editor buffer.
                fun flushOpenEditor() {
                    val editing = currentEditorView?.currentFilePath()
                    if (editing != null && (editing == tabToSave.path || editing == fullPath)) {
                        currentEditorView?.flushPendingContent()?.let { IdeDaemonManager.updateTabContentImmediate(editing, it) }
                    }
                }
                flushOpenEditor()
                val source = IdeDaemonManager.openTabs.value.find { it.path == tabToSave.path }
                if (source == null) {
                    AppToastHelper.showToast(context.getString(R.string.ide_screen_failed_save_file), ChatToastType.ERROR)
                    return@FileExplorerDialog
                }
                val target = IdeDaemonManager.openTabs.value.find { it.path == fullPath }
                val ownerScope = com.agclio.data.local.RustPublicServices.editorConnectionScope()
                val homeMarker = target?.homeMarker ?: com.agclio.data.local.RustPublicServices.homeMutationMarker(
                    listOf(fullPath).filter { it != "~" && !it.startsWith("~/") })
                if (source.path == fullPath) {
                    // A Save As to the same path is a normal conditional save, not a copied buffer.
                    val content = source.content
                    val closeOnSuccess = closeAfterSaveAs
                    coroutineScope.launch {
                        if (com.agclio.data.local.RustPublicServices.editorConnectionScope() != ownerScope ||
                            IdeDaemonManager.openTabs.value.find { it.path == fullPath } != source) return@launch
                        val res = IdeApiClient.saveFileDetailed(fullPath, content, source.originalHash.ifBlank {
                            com.agclio.data.daemon.computeSha256(source.originalContent) }, force = false)
                        if (res is FileSaveResult.Success) {
                            flushOpenEditor()
                            if (com.agclio.data.local.RustPublicServices.editorConnectionScope() != ownerScope) {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, "写入已完成，但编辑环境已切换，请刷新"), ChatToastType.ERROR)
                                return@launch
                            }
                            val current = IdeDaemonManager.openTabs.value.find { it.path == fullPath }
                            if (current?.editorScope != ownerScope) return@launch
                            IdeDaemonManager.markTabSaved(fullPath, res.hash, content)
                            val saved = IdeDaemonManager.openTabs.value.find { it.path == fullPath }
                            if (closeOnSuccess && saved != null && !saved.isModified) IdeDaemonManager.closeTabAfterSaveAs(saved)
                            onClearSaveAsDialog()
                            onRefreshProjects()
                        } else {
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_failed_save_file), ChatToastType.ERROR)
                        }
                    }
                    return@FileExplorerDialog
                }
                if (target != null && (target.isModified || target.diskConflict || target.isReadOnly ||
                        target.editorScope != ownerScope)) {
                    AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, "目标文件已有未保存编辑或不可覆盖"), ChatToastType.ERROR)
                    return@FileExplorerDialog
                }
                val contentToSave = source.content
                val closeOnSuccess = closeAfterSaveAs
                coroutineScope.launch {
                    if (com.agclio.data.local.RustPublicServices.editorConnectionScope() != ownerScope ||
                        IdeDaemonManager.openTabs.value.find { it.path == fullPath } != target) {
                        AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, "目标文件已变化，请重新选择"), ChatToastType.ERROR)
                        return@launch
                    }
                    val expectedHash = target?.let { it.originalHash.ifBlank { com.agclio.data.daemon.computeSha256(it.originalContent) } }
                    val res = IdeApiClient.saveFileDetailed(path = fullPath, content = contentToSave,
                        expectedHash = expectedHash, force = target == null)
                    when (res) {
                        is FileSaveResult.Success -> {
                            flushOpenEditor()
                            if (com.agclio.data.local.RustPublicServices.editorConnectionScope() != ownerScope) {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, "写入已完成，但编辑环境已切换，请刷新"), ChatToastType.ERROR)
                                return@launch
                            }
                            val targetApplied = IdeDaemonManager.applySaveAsReceipt(fullPath, cleanFileName, target,
                                contentToSave, res.hash, ownerScope, homeMarker, select = !closeOnSuccess)
                            val sourceClosed = targetApplied && IdeDaemonManager.closeTabAfterSaveAs(source)
                            onClearSaveAsDialog()
                            onRefreshProjects()
                            if (targetApplied && sourceClosed) {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_saved_to_path, fullPath), ChatToastType.SUCCESS)
                            } else {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_saved_to_path, fullPath) +
                                    "；新的未保存编辑已保留，请检查标签页。", ChatToastType.ERROR, longDuration = true)
                            }
                        }
                        is FileSaveResult.Conflict -> {
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, res.message), ChatToastType.ERROR, longDuration = true)
                        }
                        is FileSaveResult.Error -> {
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, res.message), ChatToastType.ERROR, longDuration = true)
                        }
                    }
                }
            },
            onDismiss = onClearSaveAsDialog
        )
    }

    // Binary / Non-Text File Warning Confirmation Dialog
    binaryWarningDialog?.let { tabInfo ->
        DsConfirmDialog(
            title = stringResource(R.string.ide_screen_non_text_file_warning),
            message = stringResource(R.string.ide_screen_appears_to_be_a_non_text_binary, tabInfo.name.toString(), tabInfo.mimeType.toString()),
            confirmLabel = stringResource(R.string.ide_screen_open_anyway),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                IdeDaemonManager.openOrSelectTab(tabInfo.path, tabInfo.name, tabInfo.content)
                onDismissBinaryWarning()
                coroutineScope.launch { drawerState.close() }
            },
            onDismiss = onDismissBinaryWarning
        ) {
            Text(
                text = stringResource(R.string.ide_screen_opening_it_in_the_text_editor_may),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    // Add Run Configuration Dialog
    if (showAddProfileDialog) {
        val projPath = activeProject?.path ?: ""
        AddRunProfileDialog(
            projectPath = projPath,
            activeFilePath = activeTabPath,
            onDismiss = onDismissAddProfileDialog,
            onSaveProfile = { newProfile ->
                onDismissAddProfileDialog()
                val connection = com.agclio.data.local.RustPublicServices.editorConnectionScope()
                coroutineScope.launch {
                    val saved = RunConfigManager.addConfiguration(projPath, newProfile)
                    if (saved) {
                        if (IdeDaemonManager.activeProject.value?.path == projPath &&
                            connection == com.agclio.data.local.RustPublicServices.editorConnectionScope()) {
                            onSelectProfileName(newProfile.name)
                        }
                        AppToastHelper.showToast(context.getString(R.string.ide_screen_added_run_config, newProfile.name))
                    } else {
                        AppToastHelper.showToast(context.getString(R.string.workspace_guidance_run_save_failed), ChatToastType.ERROR)
                    }
                }
            }
        )
    }
}

@Composable
private fun AddRunProfileDialog(
    projectPath: String,
    activeFilePath: String?,
    onDismiss: () -> Unit,
    onSaveProfile: (RunConfiguration) -> Unit
) {
    val defaultRunner = activeFilePath?.let { RunConfigManager.getDefaultRunnerForFile(it, projectPath) }

    var profileName by remember { mutableStateOf(defaultRunner?.name ?: "自定义运行") }
    var commandInput by remember { mutableStateOf(defaultRunner?.command ?: "python3 \"\${file}\"") }
    var cwdInput by remember { mutableStateOf(defaultRunner?.cwd ?: "\${workspaceFolder}") }
    var isDefault by remember { mutableStateOf(false) }

    val presets = listOf(
        "Python" to "python3 \"\${file}\"",
        "Node.js" to "node \"\${file}\"",
        "C 程序" to "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && gcc -Wall -O2 \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
        "C++" to "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && g++ -Wall -O2 \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
        "TypeScript" to "npx tsx \"\${file}\"",
        "PHP" to "php \"\${file}\"",
        "Bash Shell" to "bash \"\${file}\"",
        "Rust" to "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && rustc \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
        "Go" to "go run \"\${file}\"",
        "开发服务器" to "npm run dev"
    )

    var choosingPreset by remember { mutableStateOf(false) }
    var presetQuery by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    val closePresets = {
        focusManager.clearFocus()
        choosingPreset = false
        presetQuery = ""
    }
    val saveProfile: () -> Unit = {
        focusManager.clearFocus()
        onSaveProfile(
            RunConfiguration(
                name = profileName.trim().ifEmpty { "运行配置" },
                type = "terminal",
                command = commandInput.trim(),
                cwd = cwdInput.trim().ifEmpty { "\${workspaceFolder}" },
                isDefault = isDefault,
            ),
        )
    }

    DsBottomSheet(
        onDismiss = { if (choosingPreset) closePresets() else onDismiss() },
        imePadding = true,
    ) {
        BackHandler(enabled = choosingPreset, onBack = closePresets)
        DsMorphingContent(
            targetState = choosingPreset,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, showing -> if (showing) 1 else -1 },
            label = "ide_run_profile_preset",
        ) { showPresets ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsSheetHeightCap(0.85f)
                    .padding(horizontal = AgclioDesign.spacing.lg),
            ) {
                if (showPresets) {
                    DsSheetHeader(
                        title = stringResource(R.string.ide_screen_quick_presets),
                        leading = {
                            DsIconButton(
                                icon = DsRoundedIcons.Back,
                                label = stringResource(R.string.agent_approval_panel_back),
                                onClick = closePresets,
                            )
                        },
                    )
                    DsCompactSearchField(
                        value = presetQuery,
                        onValueChange = { presetQuery = it },
                        placeholder = stringResource(R.string.agclio_settings_picker_search),
                        clearDescription = stringResource(R.string.terminal_find_clear),
                        onRequestFocus = {},
                        modifier = Modifier.fillMaxWidth().padding(bottom = AgclioDesign.spacing.sm),
                    )
                    val filtered = presets.filter { (name, _) ->
                        name.contains(presetQuery.trim(), ignoreCase = true)
                    }
                    DsSheetScrollColumn(modifier = Modifier.weight(1f, fill = false)) {
                        if (filtered.isEmpty()) {
                            DsEmptyState(
                                icon = DsRoundedIcons.Search,
                                title = stringResource(R.string.agclio_settings_picker_empty),
                                kind = DsEmptyStateKind.SEARCH,
                            )
                        }
                        filtered.forEach { (presetName, presetCmd) ->
                            DsChoiceRow(
                                title = presetName,
                                selected = profileName == presetName && commandInput == presetCmd,
                                onClick = {
                                    profileName = presetName
                                    commandInput = presetCmd
                                    closePresets()
                                },
                            )
                        }
                    }
                } else {
                    DsSheetHeader(title = stringResource(R.string.ide_screen_add_run_configuration_2)) {
                        DsIconButton(
                            icon = DsRoundedIcons.Check,
                            label = stringResource(R.string.ide_screen_save_profile),
                            onClick = saveProfile,
                        )
                    }
                    DsSheetScrollColumn(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsSettingsRow(
                            title = stringResource(R.string.ide_screen_quick_presets),
                            trailingText = presets.firstOrNull { it.first == profileName && it.second == commandInput }?.first,
                            showChevron = true,
                            onClick = {
                                focusManager.clearFocus()
                                choosingPreset = true
                            },
                        )
                        DsFormFieldRow(
                            label = stringResource(R.string.ide_screen_profile_name),
                            value = profileName,
                            onValueChange = { profileName = it },
                        )
                        // Commands can contain multiple lines; keep the shared multiline editor here.
                        DsTextField(
                            value = commandInput,
                            onValueChange = { commandInput = it },
                            label = stringResource(R.string.ide_screen_command_to_execute),
                            placeholder = stringResource(R.string.ide_screen_python3_file),
                            singleLine = false,
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        DsFormFieldRow(
                            label = stringResource(R.string.ide_screen_working_directory_cwd),
                            value = cwdInput,
                            onValueChange = { cwdInput = it },
                            placeholder = stringResource(R.string.ide_screen_workspacefolder),
                        )
                        DsSettingsRow(
                            title = stringResource(R.string.ide_screen_set_as_default_run_profile),
                            trailing = {
                                DsSwitch(checked = isDefault, onCheckedChange = { isDefault = it })
                            },
                        )
                        DsSectionFooter(text = stringResource(R.string.ide_screen_saved_into_agclio_run_json_in_your))
                        DsSectionFooter(
                            text = stringResource(R.string.ide_screen_supported_variables) + ": " +
                                stringResource(R.string.ide_screen_file_filebasename_filebasenamenoextension_filedirname),
                        )
                    }
                }
            }
        }
    }
}
