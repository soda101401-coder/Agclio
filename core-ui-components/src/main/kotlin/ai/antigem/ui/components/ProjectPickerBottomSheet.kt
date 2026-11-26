package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsGroupedRowShape
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.File

@Composable
fun ProjectPickerDialog(
    projects: List<ProjectItem>,
    activeProject: ProjectItem?,
    onSelectProject: (ProjectItem?) -> Unit,
    onBrowseFolder: () -> Unit,
    onCloneRepo: (() -> Unit)? = null,
    onCreateCloud: (() -> Unit)? = null,
    onManageWorkspaces: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    /** Extra items at the bottom of the list (the Antigravity cloud projects). */
    cloudSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = null,
    /** A cloud project is picked: no local choice shows as selected. */
    cloudSelected: Boolean = false,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val cardColor = dsGroupedCardColor()
    val initialIndex = remember {
        if (!cloudSelected && !activeProject?.path.isNullOrBlank()) {
            (projects.indexOfFirst { it.path == activeProject?.path } + 1).coerceAtLeast(0)
        } else 0
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BoxWithConstraints {
            val panelWidth = (maxWidth - 32.dp).coerceIn(0.dp, 400.dp)
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = dsGroupedCanvasColor(),
                modifier = Modifier.width(panelWidth).heightIn(max = maxHeight * 0.88f)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "工作区",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f).padding(start = 4.dp)
                        )
                        if (onRefresh != null) {
                            IconButton(onClick = onRefresh) {
                                Icon(Icons.Default.Refresh, stringResource(R.string.agent_sheet_ui_refresh), tint = colors.onSurfaceVariant)
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Outlined.Close, stringResource(R.string.accounts_ui_close), tint = colors.onSurfaceVariant)
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f, fill = false).fillMaxWidth().selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        item(key = "local_header") {
                            Text(
                                text = "本地",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                            )
                        }
                        val count = projects.size + 1
                        item(key = "local_none") {
                            WorkspacePickerRow(
                                title = stringResource(R.string.project_picker_bottom_sheet_general_no_workspace),
                                description = null,
                                icon = Icons.Outlined.Public,
                                selected = !cloudSelected && activeProject?.path.isNullOrBlank(),
                                index = 0,
                                count = count
                            ) {
                                onSelectProject(null)
                                onDismiss()
                            }
                        }
                        itemsIndexed(projects, key = { _, project -> project.path }) { index, project ->
                            WorkspacePickerRow(
                                title = project.name.ifBlank { File(project.path).name.ifBlank { project.path } },
                                description = null,
                                icon = Icons.Outlined.Folder,
                                selected = !cloudSelected && activeProject?.path == project.path,
                                index = index + 1,
                                count = count
                            ) {
                                onSelectProject(project)
                                onDismiss()
                            }
                        }
                        if (cloudSection != null) {
                            item(key = "cloud_spacer") { Spacer(Modifier.height(14.dp)) }
                            cloudSection.invoke(this)
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                    val actions = buildList<Triple<ImageVector, String, () -> Unit>> {
                        add(
                            Triple(
                                Icons.Outlined.FolderOpen,
                                "打开文件夹",
                                {
                                    onDismiss()
                                    onBrowseFolder()
                                }
                            )
                        )
                        if (onCloneRepo != null) {
                            add(
                                Triple(
                                    Icons.Outlined.CloudDownload,
                                    stringResource(R.string.project_picker_bottom_sheet_use_git_repository),
                                    {
                                        onDismiss()
                                        onCloneRepo()
                                    }
                                )
                            )
                        }
                        if (onCreateCloud != null) {
                            add(
                                Triple(
                                    Icons.Outlined.CloudUpload,
                                    stringResource(R.string.agy_cloud_ui_new_cloud_project),
                                    {
                                        onDismiss()
                                        onCreateCloud()
                                    }
                                )
                            )
                        }
                        if (onManageWorkspaces != null) {
                            add(
                                Triple(
                                    Icons.Outlined.Settings,
                                    "管理工作区",
                                    {
                                        onDismiss()
                                        onManageWorkspaces()
                                    }
                                )
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        actions.forEachIndexed { index, (icon, label, action) ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = dsGroupedRowShape(index, actions.size, AntiGemDesign.radii.cardGroup),
                                color = cardColor
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(onClick = action)
                                        .heightIn(min = 50.dp)
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun WorkspacePickerRow(
    title: String,
    description: String?,
    icon: ImageVector,
    selected: Boolean,
    index: Int,
    count: Int,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = dsGroupedRowShape(index, count, AntiGemDesign.radii.cardGroup),
        color = if (selected) dsSoftSelectedFill() else dsGroupedCardColor()
    ) {
        Row(
            Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick)
                .heightIn(min = if (description.isNullOrBlank()) 52.dp else 64.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!description.isNullOrBlank()) {
                    Text(
                        description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (selected) Icon(Icons.Outlined.Check, null, Modifier.size(20.dp), tint = colors.onSurface)
        }
    }
}
