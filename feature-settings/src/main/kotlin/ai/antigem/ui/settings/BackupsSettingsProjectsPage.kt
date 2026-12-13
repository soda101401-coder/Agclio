@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSegmentedContent

data class ProjectBackupManifestItem(
    val name: String,
    val originalPath: String,
    val backupSubpath: String
)

/** Path segment containment, not raw prefix matching (foo must not include foobar). */
internal fun backupPathIncludes(parent: String, path: String): Boolean =
    parent == path || path.startsWith("$parent/")

internal fun backupSelectionRoots(selected: Set<String>): Set<String> =
    selected.filterTo(mutableSetOf()) { key ->
        selected.none { other -> other != key && backupPathIncludes(other, key) }
    }

/** Unchecking a child clears covering ancestors, but keeps other selected branches. */
internal fun toggleBackupSelection(available: Set<String>, selected: Set<String>, key: String): Set<String> {
    if (key !in available) return selected
    return if (key in selected) {
        selected.filterTo(mutableSetOf()) { path ->
            !backupPathIncludes(key, path) && !backupPathIncludes(path, key)
        }
    } else {
        selected + available.filter { path -> backupPathIncludes(key, path) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProjectsBackupRestorePage(
    onDismiss: () -> Unit,
    onRequestStoragePermission: (() -> Unit) -> Unit,
    onExecuteScript: (ScriptExecutionInfo) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Backup, 1 = Restore
    // Projects list from IdeDaemonManager
    val allProjects by IdeDaemonManager.projects.collectAsState()
    var loadingProjects by remember { mutableStateOf(true) }
    val homeDir = remember { File(context.filesDir, "home").absolutePath.trimEnd('/') }

    fun normalizeProjectPath(p: String, home: String): String {
        var clean = p.trim().removePrefix("file://").trim()
        if (clean.startsWith("~/")) {
            clean = home + clean.removePrefix("~")
        } else if (clean == "~") {
            clean = home
        }
        if (clean.startsWith("/data/user/0/")) {
            clean = "/data/data/" + clean.removePrefix("/data/user/0/")
        }
        clean = clean.replace(Regex("/+"), "/")
        return clean.trimEnd('/')
    }

    // Filter out root $HOME, root filesystem paths, and duplicates
    val validProjects = remember(allProjects, homeDir) {
        val normHome = normalizeProjectPath(homeDir, homeDir)
        allProjects.filter { proj ->
            val p = normalizeProjectPath(proj.path, normHome)
            p.isNotBlank() && p != normHome && p != "/" && p != "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}/files" && p != "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}"
        }.distinctBy { normalizeProjectPath(it.path, normHome) }
    }

    LaunchedEffect(Unit) {
        try {
            IdeDaemonManager.loadProjects()
        } finally {
            loadingProjects = false
        }
    }

    // --- Backup Tab State ---
    val normalizedHome = remember(homeDir) { normalizeProjectPath(homeDir, homeDir) }
    val projectKeys = remember(validProjects, normalizedHome) {
        validProjects.associate { it.path to normalizeProjectPath(it.path, normalizedHome) }
    }
    val availableKeys = remember(projectKeys) { projectKeys.values.toSet() }
    var selectedProjectKeys by remember { mutableStateOf(emptySet<String>()) }
    var hasAutoSelected by remember { mutableStateOf(false) }
    var backupMode by remember { mutableStateOf("git") } // "git" or "full"
    var searchQuery by remember { mutableStateOf("") }

    // Default to all projects once; retain normalized selection across refreshes.
    LaunchedEffect(availableKeys) {
        if (!hasAutoSelected && availableKeys.isNotEmpty()) {
            selectedProjectKeys = availableKeys
            hasAutoSelected = true
        } else if (hasAutoSelected) {
            selectedProjectKeys = availableKeys.filterTo(mutableSetOf()) { key ->
                selectedProjectKeys.any { parent -> backupPathIncludes(parent, key) }
            }
        }
    }

    val filteredProjects = remember(validProjects, searchQuery) {
        if (searchQuery.isBlank()) validProjects
        else validProjects.filter { it.name.contains(searchQuery, ignoreCase = true) || it.path.contains(searchQuery, ignoreCase = true) }
    }

    val selectedKeys = remember(selectedProjectKeys, availableKeys) {
        availableKeys.filterTo(mutableSetOf()) { key ->
            selectedProjectKeys.any { parent -> backupPathIncludes(parent, key) }
        }
    }
    val selectedCount = selectedKeys.size

    // Build nested tree list with path normalization
    val flattenedTree = remember(filteredProjects, homeDir) {
        val normHome = normalizeProjectPath(homeDir, homeDir)
        val normMap = filteredProjects.associateWith { normalizeProjectPath(it.path, normHome) }
        val sorted = filteredProjects.sortedBy { normMap[it]?.length ?: 0 }

        fun findParent(proj: ProjectItem): ProjectItem? {
            val childNorm = normMap[proj] ?: return null
            return sorted.filter { parent ->
                val parentNorm = normMap[parent] ?: ""
                parentNorm.isNotBlank() && parentNorm != childNorm && childNorm.startsWith("$parentNorm/")
            }.maxByOrNull { normMap[it]?.length ?: 0 }
        }

        val parentMap = mutableMapOf<String, ProjectItem?>()
        filteredProjects.forEach { proj ->
            parentMap[proj.path] = findParent(proj)
        }

        val result = mutableListOf<Triple<ProjectItem, Int, ProjectItem?>>() // item, level, parent
        fun addNodeAndChildren(proj: ProjectItem, level: Int) {
            result.add(Triple(proj, level, parentMap[proj.path]))
            val children = filteredProjects.filter { parentMap[it.path]?.path == proj.path }
            children.forEach { child ->
                addNodeAndChildren(child, level + 1)
            }
        }

        val roots = filteredProjects.filter { parentMap[it.path] == null }
        roots.forEach { root ->
            addNodeAndChildren(root, 0)
        }
        result
    }

    val effectiveBackupPaths = remember(selectedKeys, projectKeys) {
        val roots = backupSelectionRoots(selectedKeys)
        validProjects.filter { projectKeys[it.path] in roots }.map { it.path }
    }

    // --- Restore Tab State ---
    var restoreZipPath by remember { mutableStateOf("") }
    var conflictStrategy by remember { mutableStateOf("bak") } // "bak" or "overwrite"
    var customRestoreDir by remember { mutableStateOf("") }
    var useCustomRestoreDir by remember { mutableStateOf(false) }
    var manifestProjects by remember { mutableStateOf<List<ProjectBackupManifestItem>>(emptyList()) }
    var manifestBackupMode by remember { mutableStateOf<String?>(null) }
    var isInspectingArchive by remember { mutableStateOf(false) }
    var archiveError by remember { mutableStateOf<String?>(null) }

    val inspectArchive: (String) -> Unit = { path ->
        if (path.isBlank()) {
            manifestProjects = emptyList()
            manifestBackupMode = null
            archiveError = null
        } else {
            scope.launch(Dispatchers.IO) {
                isInspectingArchive = true
                archiveError = null
                try {
                    val file = File(path)
                    if (!file.exists()) {
                        withContext(Dispatchers.Main) {
                            archiveError = "找不到压缩包：$path"
                            manifestProjects = emptyList()
                            isInspectingArchive = false
                        }
                    } else {
                        val zip = ZipFile(file)
                        val entry = zip.getEntry("antigem_project_manifest.json")
                            ?: zip.getEntry(".antigem_project_manifest.json")
                        if (entry != null) {
                            val stream = zip.getInputStream(entry)
                            val content = stream.bufferedReader().use { it.readText() }
                            val json = JSONObject(content)
                            val projectsArr = json.optJSONArray("projects") ?: JSONArray()
                            val list = mutableListOf<ProjectBackupManifestItem>()
                            for (i in 0 until projectsArr.length()) {
                                val obj = projectsArr.getJSONObject(i)
                                list.add(
                                    ProjectBackupManifestItem(
                                        name = obj.optString("name", "Project"),
                                        originalPath = obj.optString("original_path", ""),
                                        backupSubpath = obj.optString("backup_subpath", "")
                                    )
                                )
                            }
                            val mode = json.optString("backup_mode", "git")
                            zip.close()
                            withContext(Dispatchers.Main) {
                                manifestProjects = list
                                manifestBackupMode = mode
                                isInspectingArchive = false
                            }
                        } else {
                            val entries = zip.entries().asSequence().map { it.name }.toList()
                            zip.close()
                            val roots = entries.map { it.substringBefore('/') }.filter { it.isNotBlank() && !it.startsWith("__") }.distinct()
                            val list = roots.map { ProjectBackupManifestItem(name = it, originalPath = "", backupSubpath = it) }
                            withContext(Dispatchers.Main) {
                                manifestProjects = list
                                manifestBackupMode = "raw"
                                isInspectingArchive = false
                            }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        archiveError = "读取压缩包出错：${e.message}"
                        manifestProjects = emptyList()
                        isInspectingArchive = false
                    }
                }
            }
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    val destFile = File(context.cacheDir, "project_restore_payload_${System.currentTimeMillis()}.zip")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        restoreZipPath = destFile.absolutePath
                        inspectArchive(destFile.absolutePath)
                    }
                } catch (e: Exception) {
                    Log.e("ProjectsBackup", "Failed copying selected backup file", e)
                }
            }
        }
    }

    val background = dsGroupedCanvasColor()
    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = background
    ) {
        DsPageFrame(
            overlayHeader = true,
            containerColor = background,
            header = {
                DsTopBar(
                    title = stringResource(R.string.agclio_ui_backup_projects),
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss
                )
            }
        ) {
            Column(
                modifier = Modifier.fillMaxSize()
                    .padding(top = LocalPageHeaderHeight.current)
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.md)
            ) {
                Text(
                    text = stringResource(R.string.agclio_ui_backup_projects_summary),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = AgclioDesign.spacing.md)
                )
                val backupTabs = listOf(
                    DsSegmentOption(0, stringResource(R.string.settings_backup_section)),
                    DsSegmentOption(1, stringResource(R.string.settings_restore_section))
                )
                ai.antigem.ui.designsystem.DsSlidingSelector(
                    options = backupTabs,
                    selected = selectedTab,
                    onSelect = { selectedTab = it },
                    equalWidth = true,
                    contentPadding = PaddingValues(4.dp),
                    itemSpacing = 4.dp,
                    itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
                    minItemHeight = 40.dp
                ) { option, _, contentColor ->
                    Text(
                        text = option.label,
                        style = AgclioDesign.typography.rowTitle,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.height(AgclioDesign.spacing.lg))

                DsSegmentedContent(
                    selected = selectedTab,
                    indexOf = { it },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    label = "backup_projects_tab"
                ) { activeTab ->
                if (activeTab == 0) {
                    // ==========================================
                    // TAB 0: BACKUP PROJECTS
                    // ==========================================
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.agclio_ui_backup_packaging),
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            DsSlidingSelector(
                                options = listOf(
                                    DsSegmentOption("git", stringResource(R.string.agclio_ui_backup_clean)),
                                    DsSegmentOption("full", stringResource(R.string.agclio_ui_backup_full))
                                ),
                                selected = backupMode,
                                onSelect = { backupMode = it },
                                equalWidth = true,
                                style = DsSlidingSelectorStyle.HighContrast
                            )
                        }

                        // Select All / Deselect Bar + Count
                        val reducedMotion = AgclioDesign.reducedMotion
                        var previousSelectedCount by remember { mutableIntStateOf(selectedCount) }
                        val countDirection = if (selectedCount >= previousSelectedCount) 1 else -1
                        SideEffect {
                            if (previousSelectedCount != selectedCount) {
                                previousSelectedCount = selectedCount
                            }
                        }
                        val hasSelection = selectedCount > 0
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateContentSize(
                                    animationSpec = AppMotion.Springs.snappy(reducedMotion)
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DsRollingText(
                                text = stringResource(R.string.settings_dialog_select_projects, selectedCount.toString(), validProjects.size.toString()),
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = if (hasSelection) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                direction = countDirection,
                                modifier = Modifier.weight(1f)
                            )
                            AnimatedContent(
                                targetState = hasSelection,
                                transitionSpec = {
                                    AppMotion.Transitions.capsuleContent(reducedMotion) using SizeTransform(clip = false)
                                },
                                label = "projects_selection_bar_actions"
                            ) { active ->
                                if (active) {
                                    DsJoinedActionPair(
                                        first = DsAction(
                                            label = stringResource(R.string.select_all),
                                            onClick = { selectedProjectKeys = availableKeys }
                                        ),
                                        second = DsAction(
                                            label = stringResource(R.string.settings_dialog_deselect_all),
                                            onClick = { selectedProjectKeys = emptySet() }
                                        )
                                    )
                                } else {
                                    DsButton(
                                        text = stringResource(R.string.select_all),
                                        onClick = { selectedProjectKeys = availableKeys },
                                        kind = DsButtonKind.SECONDARY,
                                        size = DsButtonSize.COMPACT,
                                        enabled = availableKeys.isNotEmpty()
                                    )
                                }
                            }
                        }

                        // Project Items Tree List
                        if (validProjects.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                if (loadingProjects) {
                                    DsLoadingRow(stringResource(R.string.bridge_ui_checking))
                                } else {
                                    Text(
                                        text = stringResource(R.string.settings_dialog_no_open_projects_or_workspaces_detected_in),
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
                            ) {
                                items(flattenedTree, key = { projectKeys.getValue(it.first.path) }) { (proj, level, _) ->
                                    val key = projectKeys.getValue(proj.path)
                                    val isSelected = key in selectedKeys
                                    val toggleNode: () -> Unit = {
                                        selectedProjectKeys = toggleBackupSelection(availableKeys, selectedKeys, key)
                                    }
                                    val displayPath = if (key.startsWith("$normalizedHome/")) {
                                        "~/" + key.removePrefix("$normalizedHome/")
                                    } else proj.path

                                    Box(
                                        Modifier.fillMaxWidth()
                                            .clip(ai.antigem.ui.designsystem.dsGroupedRowShape(
                                                index = flattenedTree.indexOfFirst { it.first.path == proj.path },
                                                count = flattenedTree.size,
                                                outside = AgclioDesign.radii.cardGroup,
                                                inside = AgclioDesign.spacing.xs
                                            ))
                                            .background(ai.antigem.ui.designsystem.dsGroupedCardColor())
                                    ) {
                                        DsSettingsRow(
                                            title = proj.name,
                                            modifier = Modifier.padding(start = (level.coerceAtMost(4) * 14).dp),
                                            subtitle = displayPath,
                                            icon = DsRoundedIcons.Folder,
                                            trailing = {
                                                DsCheckbox(
                                                    checked = isSelected,
                                                    onCheckedChange = { toggleNode() }
                                                )
                                            },
                                            onClick = toggleNode
                                        )
                                    }
                                }
                            }
                        }

                        // Backup Action Button
                        DsButton(
                            text = if (effectiveBackupPaths.size == selectedCount) stringResource(R.string.settings_dialog_backup_selected_projects, selectedCount.toString())
                                   else stringResource(R.string.settings_dialog_backup_selected_projects_workspace_roots, selectedCount.toString(), effectiveBackupPaths.size.toString()),
                            onClick = {
                                if (effectiveBackupPaths.isEmpty()) {
                                    AppToastHelper.showToast(context.getString(R.string.settings_no_backup_projects))
                                    return@DsButton
                                }
                                onRequestStoragePermission {
                                    val targetsFile = File(context.cacheDir, "backup_targets_${System.currentTimeMillis()}.txt")
                                    targetsFile.writeText(effectiveBackupPaths.joinToString("\n"))
                                    onDismiss()
                                    onExecuteScript(
                                        ScriptExecutionInfo(
                                            title = context.getString(R.string.settings_projects_backup_script),
                                            scriptName = "backup_projects",
                                            args = listOf("", backupMode, "--paths-file", targetsFile.absolutePath)
                                        )
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = DsButtonKind.PRIMARY,
                            enabled = selectedCount > 0,
                            leadingIcon = DsRoundedIcons.Archive
                        )
                    }
                } else {
                    // ==========================================
                    // TAB 1: RESTORE PROJECTS
                    // ==========================================
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // File Picker Input
                        DsTextField(
                            value = restoreZipPath,
                            onValueChange = {
                                restoreZipPath = it
                                inspectArchive(it.trim())
                            },
                            label = stringResource(R.string.settings_dialog_projects_archive_file_path),
                            singleLine = true,
                            trailingIcon = {
                                DsIconButton(
                                    icon = DsRoundedIcons.FolderOpen,
                                    label = stringResource(R.string.settings_dialog_choose_file),
                                    onClick = { filePickerLauncher.launch("*/*") }
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "/sdcard/Download/projects.zip"
                        )

                        // Archive Inspection Summary
                        if (isInspectingArchive) {
                            DsLoadingRow(label = stringResource(R.string.settings_dialog_inspecting_archive_contents_manifest))
                        }

                        archiveError?.let { err ->
                            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                        }

                        if (manifestProjects.isNotEmpty()) {
                            SettingsGroupCard {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = stringResource(R.string.settings_dialog_projects_in_archive, manifestProjects.size.toString()),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        manifestBackupMode?.let { mode ->
                                            Text(stringResource(R.string.settings_dialog_mode, mode.toString()), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }

                                    manifestProjects.forEach { item ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.padding(vertical = 2.dp)
                                        ) {
                                            Icon(DsRoundedIcons.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
                                            Column {
                                                Text(item.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                                if (item.originalPath.isNotBlank()) {
                                                    Text(
                                                        stringResource(R.string.settings_dialog_target, item.originalPath.toString()),
                                                        fontSize = 10.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.agclio_ui_backup_conflict),
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            DsSlidingSelector(
                                options = listOf(
                                    DsSegmentOption("bak", stringResource(R.string.agclio_ui_backup_keep)),
                                    DsSegmentOption("overwrite", stringResource(R.string.agclio_ui_backup_overwrite))
                                ),
                                selected = conflictStrategy,
                                onSelect = { conflictStrategy = it },
                                equalWidth = true,
                                style = DsSlidingSelectorStyle.HighContrast
                            )
                        }
                        DsSettingsGroup(1) {
                            DsSettingsRow(
                                title = stringResource(R.string.settings_dialog_restore_to_custom_parent_directory),
                                trailing = { DsSwitch(useCustomRestoreDir, { useCustomRestoreDir = it }) }
                            )
                        }

                        DsExpandableContent(expanded = conflictStrategy == "overwrite") {
                            BackupNote(stringResource(R.string.settings_dialog_overwrites_matching_files_directly_inside_target_direc))
                        }

                        DsExpandableContent(expanded = useCustomRestoreDir) {
                            DsTextField(
                                value = customRestoreDir,
                                onValueChange = { customRestoreDir = it },
                                label = stringResource(R.string.settings_dialog_custom_restore_directory),
                                placeholder = "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}/files/home/restored_projects",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        var confirmOverwrite by remember { mutableStateOf(false) }
                        fun runRestore(zipPath: String) {
                            onDismiss()
                            onExecuteScript(
                                ScriptExecutionInfo(
                                    title = context.getString(R.string.settings_projects_restore_script),
                                    scriptName = "restore_projects",
                                    args = listOf(zipPath, conflictStrategy, if (useCustomRestoreDir) customRestoreDir.trim() else "") +
                                        validProjects.map { normalizeProjectPath(it.path, homeDir) }
                                )
                            )
                        }
                        // Restore Action Button
                        DsButton(
                            text = stringResource(R.string.settings_dialog_start_restore_restore_projects),
                            onClick = {
                                val zipPath = restoreZipPath.trim()
                                if (zipPath.isBlank()) {
                                    AppToastHelper.showToast(context.getString(R.string.settings_choose_backup_zip))
                                    return@DsButton
                                }
                                if (conflictStrategy == "overwrite") {
                                    confirmOverwrite = true
                                } else {
                                    runRestore(zipPath)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = if (conflictStrategy == "overwrite") DsButtonKind.DANGER else DsButtonKind.PRIMARY,
                            enabled = restoreZipPath.isNotBlank(),
                            leadingIcon = DsRoundedIcons.BackupRestore
                        )
                        if (confirmOverwrite) {
                            DsConfirmDialog(
                                title = "覆盖现有项目文件？",
                                message = "当前冲突策略为「覆盖」，恢复过程将直接替换目标目录中的同名文件且无法撤销。",
                                confirmLabel = stringResource(R.string.settings_dialog_start_restore_restore_projects),
                                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                                destructive = true,
                                onDismiss = { confirmOverwrite = false },
                                onConfirm = {
                                    confirmOverwrite = false
                                    runRestore(restoreZipPath.trim())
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
