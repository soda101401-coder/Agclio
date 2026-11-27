package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.pressScaleFeedback
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.runtime.getValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.foundation.BorderStroke
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
    onSelectProject: (ProjectItem?) -> Boolean,
    onBrowseFolder: () -> Unit,
    onCloneRepo: (() -> Unit)? = null,
    onCreateCloud: (() -> Unit)? = null,
    onManageWorkspaces: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    /** Extra items at the bottom of the list (the Antigravity cloud projects). */
    cloudSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = null,
    /** A cloud project is picked: no local choice shows as selected. */
    cloudSelected: Boolean = false,
    editable: Boolean = true,
    allowNoWorkspace: Boolean = true,
    onChangeWorkingDirectory: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ai.antigem.ui.designsystem.ApplyPlainPopoverWindow(matchParentWidth = true)
        BoxWithConstraints(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            val panelWidth = (maxWidth - 32.dp).coerceIn(0.dp, 400.dp)
            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.composer),
                color = dsGroupedCardColor(),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shadowElevation = if (isAppInDarkTheme()) 0.dp else 4.dp,
                tonalElevation = 0.dp,
                modifier = Modifier.width(panelWidth).heightIn(max = maxHeight * 0.88f)
            ) {
                ProjectPickerContent(
                    projects = projects, activeProject = activeProject, onSelectProject = onSelectProject,
                    onBrowseFolder = onBrowseFolder, onCloneRepo = onCloneRepo, onCreateCloud = onCreateCloud,
                    onManageWorkspaces = onManageWorkspaces, onRefresh = onRefresh, cloudSection = cloudSection,
                    cloudSelected = cloudSelected, editable = editable,
                    allowNoWorkspace = allowNoWorkspace, onChangeWorkingDirectory = onChangeWorkingDirectory,
                    onDismiss = onDismiss
                )
            }
        }
    }
}

@Composable
fun ProjectPickerContent(
    projects: List<ProjectItem>,
    activeProject: ProjectItem?,
    onSelectProject: (ProjectItem?) -> Boolean,
    onBrowseFolder: () -> Unit,
    onCloneRepo: (() -> Unit)? = null,
    onCreateCloud: (() -> Unit)? = null,
    onManageWorkspaces: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    /** Extra items at the bottom of the list (the Antigravity cloud projects). */
    cloudSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = null,
    /** A cloud project is picked: no local choice shows as selected. */
    cloudSelected: Boolean = false,
    editable: Boolean = true,
    allowNoWorkspace: Boolean = true,
    onChangeWorkingDirectory: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    inline: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val actions = buildList<Triple<ImageVector, String, () -> Unit>> {
        if (editable) add(Triple(DsRoundedIcons.FolderOpen, "打开文件夹", onBrowseFolder))
        onCloneRepo?.takeIf { editable }?.let { add(Triple(Icons.Outlined.CloudDownload, "Git 仓库", it)) }
        onCreateCloud?.let { add(Triple(Icons.Outlined.CloudUpload, "新建云项目", it)) }
        onManageWorkspaces?.let { add(Triple(DsRoundedIcons.Settings, "管理工作区", it)) }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "工作区", style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, color = colors.onSurface,
                modifier = Modifier.weight(1f)
            )
            if (onChangeWorkingDirectory != null) {
                TextButton(onClick = onChangeWorkingDirectory) {
                    Text(stringResource(R.string.agent_working_directory))
                }
            }
            if (onRefresh != null) {
                DsIconButton(
                    icon = DsRoundedIcons.Refresh,
                    label = stringResource(R.string.agent_sheet_ui_refresh),
                    onClick = onRefresh,
                    tint = colors.onSurfaceVariant
                )
            }
            DsIconButton(
                icon = if (inline) DsRoundedIcons.Down else DsIconKind.Close.vector,
                label = stringResource(R.string.accounts_ui_close),
                onClick = onDismiss,
                tint = colors.onSurfaceVariant
            )
        }
        if (!editable) {
            Text("当前会话的工作区已绑定", style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
        }
        val listedProjects = if (activeProject != null && projects.none { it.path == activeProject.path })
            listOf(activeProject) + projects else projects
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth().selectableGroup(),
            contentPadding = PaddingValues(bottom = 4.dp)
        ) {
            if (allowNoWorkspace) item(key = "local_none") {
                WorkspacePickerRow(
                    title = "无工作区",
                    description = "不指定项目目录", icon = Icons.Outlined.FolderOff,
                    selected = !cloudSelected && activeProject?.path.isNullOrBlank(), index = 0, count = 1,
                    enabled = editable
                ) {
                    if (onSelectProject(null)) onDismiss()
                }
            }
            if (listedProjects.isNotEmpty()) item(key = "local_header") {
                Text("本地工作区", style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            itemsIndexed(listedProjects, key = { _, project -> project.path }) { index, project ->
                WorkspacePickerRow(
                    title = project.name.ifBlank { File(project.path).name.ifBlank { project.path } },
                    description = null, icon = DsRoundedIcons.Folder,
                    selected = !cloudSelected && activeProject?.path == project.path,
                    index = index, count = listedProjects.size, enabled = editable
                ) {
                    if (onSelectProject(project)) onDismiss()
                }
            }
            if (cloudSection != null) {
                item(key = "cloud_spacer") { Spacer(Modifier.height(8.dp)) }
                cloudSection.invoke(this)
            }
        }
        if (actions.isNotEmpty()) {
                ai.antigem.ui.designsystem.DsHairlineDivider(Modifier.padding(vertical = 8.dp))
                Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    actions.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            pair.forEach { (icon, label, action) ->
                                val interaction = remember { MutableInteractionSource() }
                                Row(
                                    modifier = Modifier.weight(1f)
                                        .pressScaleFeedback(interaction, pressedScale = 0.98f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(colors.surfaceVariant)
                                        .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                                            onDismiss()
                                            action()
                                        }
                                        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(icon, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                                    Text(label, style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Medium, color = colors.onSurface,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (pair.size == 1 && actions.size > 1) Spacer(Modifier.weight(1f))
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
    @Suppress("UNUSED_PARAMETER") index: Int,
    @Suppress("UNUSED_PARAMETER") count: Int,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val haptic = LocalHapticFeedback.current
    val fill by animateColorAsState(
        if (selected) dsSoftSelectedFill() else Color.Transparent,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
        label = "workspace_selection_fill"
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 1.dp)
            .pressScaleFeedback(interaction, pressedScale = 0.98f)
            .clip(RoundedCornerShape(16.dp)).background(fill)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, interactionSource = interaction, indication = null, onClick = {
                if (!selected) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            })
            .heightIn(min = if (description.isNullOrBlank()) 48.dp else 60.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!description.isNullOrBlank()) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected) Icon(DsRoundedIcons.Check, null, Modifier.size(20.dp), tint = colors.onSurface)
    }
}
