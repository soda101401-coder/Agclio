package ai.antigem.ui.ide

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import ai.antigem.data.daemon.FileNode
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SidebarTab {
    EXPLORER,
    SOURCE_CONTROL
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectSidebar(
    projects: List<ProjectItem>,
    activeProject: ProjectItem?,
    fileTree: List<FileNode>,
    activeFilePath: String?,
    onSelectProject: (ProjectItem) -> Unit,
    onOpenFileManager: () -> Unit = {},
    onRemoveProject: (ProjectItem) -> Unit = {},
    onCreateProjectRequested: () -> Unit,
    onOpenFile: (FileNode) -> Unit,
    onOpenFileDiff: (filePath: String, isStaged: Boolean) -> Unit = { _, _ -> },
    onCreateFile: (parentPath: String, name: String, isDir: Boolean) -> Unit,
    onRenameFile: (oldPath: String, newPath: String) -> Unit = { _, _ -> },
    onDeleteFile: (path: String) -> Unit,
    onOpenTerminal: (path: String) -> Unit = {},
    onRefreshTree: () -> Unit,
    modifier: Modifier = Modifier
) {
    var projectsDropdownExpanded by mutableStateOf(false)
    var selectedTab by remember { mutableStateOf(SidebarTab.EXPLORER) }
    var showCreateFileDialog by remember { mutableStateOf<String?>(null) } // parentPath
    var isNewFolderMode by remember { mutableStateOf(false) }
    var newItemName by remember { mutableStateOf("") }
    var showRenameDialog by remember { mutableStateOf<FileNode?>(null) }
    var showDeleteDialog by remember { mutableStateOf<FileNode?>(null) }
    var showDetailsDialog by remember { mutableStateOf<FileNode?>(null) }
    var expandedPaths by remember { mutableStateOf(setOf<String>()) }
    val daemonStatus by ai.antigem.data.daemon.IdeDaemonManager.status.collectAsState()

    Column(
        modifier = modifier
            .fillMaxHeight()
            .width(280.dp)
            .background(MaterialTheme.colorScheme.surface)
            .padding(8.dp)
    ) {
        // --- 1. Project Selector Header ---
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.md),
            color = dsSoftSelectedFill(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { projectsDropdownExpanded = true }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.FolderSpecial,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(19.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = activeProject?.name ?: stringResource(R.string.project_sidebar_select_project),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = activeProject?.path ?: stringResource(R.string.project_sidebar_no_project_opened),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )

                DsAnchoredPopup(
                    expanded = projectsDropdownExpanded,
                    onDismissRequest = { projectsDropdownExpanded = false }
                ) {
                    DsActionItem(
                        text = { Text(stringResource(R.string.project_sidebar_available_projects), fontWeight = FontWeight.Bold) },
                        onClick = {},
                        enabled = false
                    )
                    DsHairlineDivider()

                    if (projects.isEmpty()) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.project_sidebar_no_projects_found_in_termux)) },
                            onClick = { projectsDropdownExpanded = false }
                        )
                    } else {
                        projects.forEach { proj ->
                            val isSelected = proj.path == activeProject?.path
                            DsActionItem(
                                text = {
                                    Column {
                                        Text(
                                            text = proj.name,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSelected) AppColors.primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = proj.path,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                },
                                selected = if (proj.isCustom) null else isSelected,
                                trailingIcon = if (proj.isCustom) {
                                    {
                                        IconButton(
                                            onClick = { onRemoveProject(proj) },
                                            modifier = Modifier.size(24.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Close,
                                                contentDescription = stringResource(R.string.project_sidebar_remove_project),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                } else null,
                                onClick = {
                                    projectsDropdownExpanded = false
                                    onSelectProject(proj)
                                }
                            )
                        }
                    }

                    DsHairlineDivider()
                    DsActionItem(
                        text = { Text(stringResource(R.string.project_sidebar_browse_file_manager), color = MaterialTheme.colorScheme.primary) },
                        leadingIcon = {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        },
                        onClick = {
                            projectsDropdownExpanded = false
                            onOpenFileManager()
                        }
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.project_sidebar_new_project), color = MaterialTheme.colorScheme.primary) },
                        leadingIcon = {
                            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        },
                        onClick = {
                            projectsDropdownExpanded = false
                            onCreateProjectRequested()
                        }
                    )
                }
            }
        }

        // --- 2. Sidebar Navigation Tabs (Explorer vs Source Control) ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val explorerSelected = selectedTab == SidebarTab.EXPLORER
            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                color = if (explorerSelected) dsSoftSelectedFill() else Color.Transparent,
                border = BorderStroke(
                    width = AntiGemDesign.borders.hairline,
                    color = if (explorerSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                ),
                modifier = Modifier
                    .weight(1f)
                    .clickable { selectedTab = SidebarTab.EXPLORER }
            ) {
                Row(
                    modifier = Modifier.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Folder,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (explorerSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.project_sidebar_explorer),
                        fontSize = 12.sp,
                        fontWeight = if (explorerSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (explorerSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val gitSelected = selectedTab == SidebarTab.SOURCE_CONTROL
            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                color = if (gitSelected) dsSoftSelectedFill() else Color.Transparent,
                border = BorderStroke(
                    width = AntiGemDesign.borders.hairline,
                    color = if (gitSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                ),
                modifier = Modifier
                    .weight(1f)
                    .clickable { selectedTab = SidebarTab.SOURCE_CONTROL }
            ) {
                Row(
                    modifier = Modifier.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.AltRoute,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (gitSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "Git",
                        fontSize = 12.sp,
                        fontWeight = if (gitSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (gitSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (selectedTab == SidebarTab.SOURCE_CONTROL) {
            GitSourceControlView(
                activeProject = activeProject,
                onOpenFileDiff = onOpenFileDiff,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        } else {
            // --- 3. Explorer Action Bar (Refresh, New File, New Folder) ---
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "文件",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 11.sp
                )

                Row {
                    IconButton(
                        onClick = {
                            val rootPath = activeProject?.path ?: ""
                            if (rootPath.isNotBlank()) {
                                isNewFolderMode = false
                                showCreateFileDialog = rootPath
                            }
                        },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.NoteAdd,
                            contentDescription = stringResource(R.string.project_sidebar_new_file),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            val rootPath = activeProject?.path ?: ""
                            if (rootPath.isNotBlank()) {
                                isNewFolderMode = true
                                showCreateFileDialog = rootPath
                            }
                        },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CreateNewFolder,
                            contentDescription = stringResource(R.string.workspace_folder_browser_dialog_new_folder),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            val rootPath = activeProject?.path ?: ""
                            onOpenTerminal(rootPath)
                        },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = stringResource(R.string.floating_terminal_inspector_terminal),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    IconButton(
                        onClick = onOpenFileManager,
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.FolderOpen,
                            contentDescription = stringResource(R.string.project_sidebar_file_manager),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    IconButton(
                        onClick = onRefreshTree,
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.agent_sheet_ui_refresh),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }

            DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))

            // --- 4. Recursive File Tree ---
            if (fileTree.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .weight(1f)
                        .padding(8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (daemonStatus != ai.antigem.data.daemon.DaemonStatus.RUNNING) {
                        val ep = AuthPreferences.currentBridgeHttpUrl.removePrefix("http://").removePrefix("https://")
                        DsEmptyState(
                            icon = Icons.Default.CloudOff,
                            title = stringResource(R.string.project_sidebar_ide_server_offline),
                            subtitle = stringResource(R.string.project_sidebar_checking_auto_retrying, ep.toString()),
                            actionLabel = stringResource(R.string.project_sidebar_retry_now),
                            onAction = onRefreshTree
                        )
                    } else {
                        DsEmptyState(
                            icon = Icons.Outlined.FolderOpen,
                            title = if (activeProject == null) stringResource(R.string.project_sidebar_open_or_create_a_project_to_view) else stringResource(R.string.project_sidebar_project_is_empty)
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .weight(1f)
                ) {
                    items(fileTree) { node ->
                        FileTreeNodeItem(
                            node = node,
                            depth = 0,
                            activeFilePath = activeFilePath,
                            expandedPaths = expandedPaths,
                            onToggleExpand = { path ->
                                expandedPaths = if (expandedPaths.contains(path)) expandedPaths - path else expandedPaths + path
                            },
                            onOpenFile = onOpenFile,
                            onCreateChildFile = { parentPath, isDir ->
                                isNewFolderMode = isDir
                                showCreateFileDialog = parentPath
                                expandedPaths = expandedPaths + parentPath
                            },
                            onRenameRequested = { targetNode ->
                                showRenameDialog = targetNode
                            },
                            onDetailsRequested = { targetNode ->
                                showDetailsDialog = targetNode
                            },
                            onDeleteRequested = { targetNode ->
                                showDeleteDialog = targetNode
                            },
                            onOpenTerminal = onOpenTerminal
                        )
                    }
                }
            }
        }
    }

    // --- 1. Create File / Folder Dialog ---
    if (showCreateFileDialog != null) {
        DsConfirmDialog(
            title = if (isNewFolderMode) stringResource(R.string.project_sidebar_create_folder) else stringResource(R.string.project_sidebar_create_file),
            confirmLabel = stringResource(R.string.workspace_folder_browser_dialog_create),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = newItemName.isNotBlank(),
            onConfirm = {
                val parent = showCreateFileDialog ?: ""
                if (newItemName.isNotBlank() && parent.isNotBlank()) {
                    val fullPath = "$parent/${newItemName.trim()}"
                    expandedPaths = expandedPaths + parent
                    onCreateFile(fullPath, newItemName.trim(), isNewFolderMode)
                    newItemName = ""
                    showCreateFileDialog = null
                }
            },
            onDismiss = { showCreateFileDialog = null }
        ) {
            DsTextField(
                value = newItemName,
                onValueChange = { newItemName = it },
                label = if (isNewFolderMode) stringResource(R.string.project_sidebar_folder_name) else stringResource(R.string.project_sidebar_file_name),
                placeholder = if (isNewFolderMode) stringResource(R.string.project_sidebar_e_g_components) else stringResource(R.string.project_sidebar_e_g_utils_py),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // --- 2. Rename Dialog ---
    showRenameDialog?.let { node ->
        var renameInput by remember(node) { mutableStateOf(node.name) }
        DsConfirmDialog(
            title = stringResource(R.string.project_sidebar_rename, (if (node.isDir) "Folder" else "File").toString()),
            confirmLabel = stringResource(R.string.agy_cloud_ui_rename),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = renameInput.trim().isNotBlank() && renameInput.trim() != node.name,
            onConfirm = {
                val trimmed = renameInput.trim()
                if (trimmed.isNotBlank() && trimmed != node.name) {
                    val parent = java.io.File(node.path).parent ?: ""
                    val newPath = if (parent.isNotBlank()) "$parent/$trimmed" else trimmed
                    showRenameDialog = null
                    onRenameFile(node.path, newPath)
                }
            },
            onDismiss = { showRenameDialog = null }
        ) {
            DsTextField(
                value = renameInput,
                onValueChange = { renameInput = it },
                label = stringResource(R.string.project_sidebar_new_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // --- 3. Delete Confirmation Dialog ---
    showDeleteDialog?.let { node ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_settings_screen_delete, (if (node.isDir) "Folder" else "File").toString()),
            message = stringResource(R.string.project_sidebar_are_you_sure_you_want_to_permanently, node.name.toString()),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                val path = node.path
                showDeleteDialog = null
                onDeleteFile(path)
            },
            onDismiss = { showDeleteDialog = null }
        )
    }

    // --- 4. File / Folder Details Dialog ---
    showDetailsDialog?.let { node ->
        ai.antigem.ui.components.FileDetailsDialog(
            name = node.name,
            path = node.path,
            isDir = node.isDir,
            size = node.size,
            childCount = if (node.isDir) node.children.size else null,
            onDismiss = { showDetailsDialog = null }
        )
    }
}

@Composable
fun FileTreeNodeItem(
    node: FileNode,
    depth: Int,
    activeFilePath: String?,
    expandedPaths: Set<String>,
    onToggleExpand: (String) -> Unit,
    onOpenFile: (FileNode) -> Unit,
    onCreateChildFile: (parentPath: String, isDir: Boolean) -> Unit,
    onRenameRequested: (FileNode) -> Unit,
    onDetailsRequested: (FileNode) -> Unit,
    onDeleteRequested: (FileNode) -> Unit,
    onOpenTerminal: (path: String) -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val isExpanded = expandedPaths.contains(node.path)
    var menuExpanded by remember { mutableStateOf(false) }
    val isActive = activeFilePath == node.path

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .padding(start = (depth * 14).dp)
                .background(
                    if (isActive) dsSoftSelectedFill()
                    else Color.Transparent,
                    shape = RoundedCornerShape(AntiGemDesign.radii.sm)
                )
                .clickable {
                    if (node.isDir) {
                        onToggleExpand(node.path)
                    } else {
                        onOpenFile(node)
                    }
                }
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (node.isDir) {
                Icon(
                    imageVector = if (isExpanded) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = if (isExpanded) Icons.Default.FolderOpen else Icons.Default.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp)
                )
            } else {
                Spacer(modifier = Modifier.width(20.dp))
                Icon(
                    imageVector = getFileIcon(node.name),
                    contentDescription = null,
                    tint = getFileIconColor(node.name),
                    modifier = Modifier.size(16.dp)
                )
            }

            Spacer(modifier = Modifier.width(6.dp))

            Text(
                text = node.name,
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 13.sp,
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            // Context Menu Button
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.chat_history_drawer_options),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                }

                DsAnchoredPopup(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    if (node.isDir) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.project_sidebar_new_file), fontSize = 13.5.sp) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.NoteAdd,
                                    contentDescription = null,
                                    tint = AppColors.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onCreateChildFile(node.path, false)
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.workspace_folder_browser_dialog_new_folder), fontSize = 13.5.sp) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.CreateNewFolder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onCreateChildFile(node.path, true)
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.floating_terminal_inspector_terminal), fontSize = 13.5.sp) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Terminal,
                                    contentDescription = null,
                                    tint = ai.antigem.theme.AppColors.success,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onOpenTerminal(node.path)
                            }
                        )
                        DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                    }
                    DsActionItem(
                        text = { Text(stringResource(R.string.agy_cloud_ui_rename), fontSize = 13.5.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.DriveFileRenameOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onRenameRequested(node)
                        }
                    )
                    if (!node.isDir) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.share_text), fontSize = 13.5.sp) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Share,
                                    contentDescription = null,
                                    tint = AppColors.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                AppToastHelper.showToast("正在准备分享文件…", ChatToastType.INFO)
                                coroutineScope.launch(Dispatchers.IO) {
                                    FileShareHelper.shareFile(
                                        context = context,
                                        filePath = node.path,
                                        fileName = node.name
                                    )
                                }
                            }
                        )
                    }
                    DsActionItem(
                        text = { Text(stringResource(R.string.explorer_dialogs_details), fontSize = 13.5.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onDetailsRequested(node)
                        }
                    )
                    DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                    DsActionItem(
                        text = { Text(stringResource(R.string.browser_screen_delete), fontSize = 13.5.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        destructive = true,
                        onClick = {
                            menuExpanded = false
                            onDeleteRequested(node)
                        }
                    )
                }
            }
        }

        if (node.isDir && node.children.isNotEmpty()) {
            DsExpandableContent(expanded = isExpanded) {
                Column {
                    node.children.forEach { child ->
                        FileTreeNodeItem(
                            node = child,
                            depth = depth + 1,
                            activeFilePath = activeFilePath,
                            expandedPaths = expandedPaths,
                            onToggleExpand = onToggleExpand,
                            onOpenFile = onOpenFile,
                            onCreateChildFile = onCreateChildFile,
                            onRenameRequested = onRenameRequested,
                            onDetailsRequested = onDetailsRequested,
                            onDeleteRequested = onDeleteRequested,
                            onOpenTerminal = onOpenTerminal
                        )
                    }
                }
            }
        }
    }
}

fun getFileIcon(filename: String): ImageVector {
    val ext = filename.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "py" -> Icons.Default.Code
        "js", "ts", "jsx", "tsx" -> Icons.Default.Javascript
        "html", "htm" -> Icons.Default.Html
        "css", "scss" -> Icons.Default.Style
        "kt", "java" -> Icons.Default.IntegrationInstructions
        "json" -> Icons.Default.DataObject
        "md" -> Icons.Default.Description
        "sh", "bash" -> Icons.Default.Terminal
        "cpp", "c", "h" -> Icons.Default.Memory
        "png", "jpg", "jpeg", "svg" -> Icons.Default.Image
        else -> Icons.Default.InsertDriveFile
    }
}

@Composable
fun getFileIconColor(filename: String): Color {
    val ext = filename.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "py" -> Color(0xFF3572A5)
        "js", "ts" -> Color(0xFFF1E05A)
        "html" -> Color(0xFFE34C26)
        "css" -> Color(0xFF563D7C)
        "kt", "java" -> Color(0xFFA97BFF)
        "json" -> Color(0xFF00B0FF)
        "md" -> Color(0xFF00E676)
        "sh" -> Color(0xFFFF9100)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

object FileShareHelper {
    private const val TAG = "FileShareHelper"

    suspend fun shareFile(
        context: Context,
        filePath: String,
        fileName: String
    ) = withContext(Dispatchers.IO) {
        try {
            val localFile = File(filePath)
            val cacheDir = File(context.cacheDir, "shared_files").apply { mkdirs() }

            // Pre-cleanup previous cached files
            try {
                cacheDir.listFiles()?.forEach { if (it.isFile) it.delete() }
            } catch (_: Exception) {}

            val shareFile = File(cacheDir, fileName)

            if (localFile.exists()) {
                localFile.copyTo(shareFile, overwrite = true)
            } else {
                val content = IdeApiClient.readFile(filePath) ?: ""
                shareFile.writeText(content)
            }

            val shareUri = try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)
            } catch (e: Exception) {
                Log.e(TAG, "FileProvider error: ${e.message}", e)
                Uri.fromFile(shareFile)
            }

            val ext = shareFile.extension.lowercase()
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"

            withContext(Dispatchers.Main) {
                launchShareChooser(context, shareUri, fileName, mimeType)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Share failed: ${e.message}", e)
            withContext(Dispatchers.Main) {
                AppToastHelper.showToast("分享出错：${e.message}", ChatToastType.ERROR)
            }
        }
    }

    private fun launchShareChooser(context: Context, uri: Uri, fileName: String, mimeType: String) {
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, fileName)
                putExtra(Intent.EXTRA_TEXT, fileName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(shareIntent, "分享 $fileName").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch share chooser: ${e.message}")
            AppToastHelper.showToast("无法打开分享面板", ChatToastType.ERROR)
        }
    }
}
