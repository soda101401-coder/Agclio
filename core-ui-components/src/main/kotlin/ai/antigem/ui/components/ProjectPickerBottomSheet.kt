package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AntiGemDesign
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsIconKind
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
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
    onOpenProjectInstructions: ((ProjectItem) -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    /** Extra items at the bottom of the list (the Antigravity cloud projects). */
    cloudSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = null,
    /** A cloud project is picked: no local choice shows as selected. */
    cloudSelected: Boolean = false,
    editable: Boolean = true,
    allowNoWorkspace: Boolean = true,
    workingDirectoryContent: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit
) {
    ai.antigem.ui.designsystem.DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ai.antigem.ui.designsystem.ApplyPlainPopoverWindow(matchParentWidth = true)
        BoxWithConstraints(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            val panelWidth = (maxWidth - 32.dp).coerceIn(0.dp, 400.dp)
            DsFloatingPopover(
                modifier = Modifier.width(panelWidth).heightIn(max = maxHeight * 0.88f),
                contentPadding = PaddingValues(0.dp),
                cornerRadius = AntiGemDesign.radii.composer,
                backdrop = true
            ) {
                ProjectPickerContent(
                    projects = projects, activeProject = activeProject, onSelectProject = onSelectProject,
                    onBrowseFolder = onBrowseFolder, onCloneRepo = onCloneRepo, onCreateCloud = onCreateCloud,
                    onManageWorkspaces = onManageWorkspaces, onOpenProjectInstructions = onOpenProjectInstructions,
                    onRefresh = onRefresh, cloudSection = cloudSection,
                    cloudSelected = cloudSelected, editable = editable,
                    allowNoWorkspace = allowNoWorkspace, workingDirectoryContent = workingDirectoryContent,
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
    onOpenProjectInstructions: ((ProjectItem) -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    /** Extra items at the bottom of the list (the Antigravity cloud projects). */
    cloudSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = null,
    /** A cloud project is picked: no local choice shows as selected. */
    cloudSelected: Boolean = false,
    editable: Boolean = true,
    allowNoWorkspace: Boolean = true,
    workingDirectoryContent: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit,
    inline: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val openFolderLabel = stringResource(R.string.workspace_picker_open_folder)
    val gitRepoLabel = stringResource(R.string.workspace_picker_git_repo)
    val createCloudLabel = stringResource(R.string.workspace_picker_create_cloud)
    val manageLabel = stringResource(R.string.workspace_picker_manage)
    val actions = buildList<Triple<ImageVector, String, () -> Unit>> {
        if (editable) add(Triple(DsRoundedIcons.FolderOpen, openFolderLabel, onBrowseFolder))
        onCloneRepo?.takeIf { editable }?.let { add(Triple(DsRoundedIcons.Download, gitRepoLabel, it)) }
        onCreateCloud?.let { add(Triple(DsRoundedIcons.Cloud, createCloudLabel, it)) }
        onManageWorkspaces?.let { add(Triple(DsRoundedIcons.Settings, manageLabel, it)) }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.workspace_picker_title), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, color = colors.onSurface,
                modifier = Modifier.weight(1f)
            )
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
            Text(stringResource(R.string.workspace_picker_bound), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
        }
        val listedProjects = if (activeProject != null && projects.none { it.path == activeProject.path })
            listOf(activeProject) + projects else projects
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth().selectableGroup(),
            contentPadding = PaddingValues(bottom = 4.dp)
        ) {
            if (workingDirectoryContent != null) item(key = "working_directory") {
                workingDirectoryContent()
                DsHairlineDivider(Modifier.padding(vertical = 6.dp))
            }
            if (allowNoWorkspace) item(key = "local_none") {
                WorkspacePickerRow(
                    title = stringResource(R.string.workspace_picker_none),
                    description = stringResource(R.string.workspace_picker_none_description), icon = DsRoundedIcons.FolderOff,
                    selected = !cloudSelected && activeProject?.path.isNullOrBlank(), index = 0, count = 1,
                    enabled = editable
                ) {
                    if (onSelectProject(null)) onDismiss()
                }
            }
            if (listedProjects.isNotEmpty()) item(key = "local_header") {
                DsSectionHeader(
                    title = stringResource(R.string.workspace_picker_local),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
            itemsIndexed(listedProjects, key = { _, project -> project.path }) { index, project ->
                val projectInstructionsLabel = stringResource(R.string.project_context_title)
                WorkspacePickerRow(
                    title = project.name.ifBlank { File(project.path).name.ifBlank { project.path } },
                    description = null, icon = DsRoundedIcons.Folder,
                    selected = !cloudSelected && activeProject?.path == project.path,
                    index = index, count = listedProjects.size, enabled = editable,
                    onMoreClick = onOpenProjectInstructions?.let { open ->
                        {
                            onDismiss()
                            open(project)
                        }
                    },
                    moreContentDescription = projectInstructionsLabel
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
            DsHairlineDivider(Modifier.padding(vertical = 8.dp))
            Column(
                Modifier.padding(horizontal = AntiGemDesign.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
            ) {
                actions.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                        pair.forEach { (icon, label, action) ->
                            DsButton(
                                text = label,
                                onClick = { onDismiss(); action() },
                                kind = DsButtonKind.OUTLINE,
                                leadingIcon = icon,
                                modifier = Modifier.weight(1f),
                                minHeight = 48.dp
                            )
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
    onMoreClick: (() -> Unit)? = null,
    moreContentDescription: String? = null,
    onClick: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    DsActionItem(
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!description.isNullOrBlank()) {
                    Text(
                        description,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalContentColor.current.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        leadingIcon = { Icon(icon, null) },
        trailingIcon = if (onMoreClick != null) {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (selected) {
                        Icon(
                            DsRoundedIcons.Check,
                            contentDescription = null,
                            modifier = Modifier.size(AntiGemDesign.iconSizes.md),
                            tint = LocalContentColor.current
                        )
                    }
                    DsIconButton(
                        icon = DsRoundedIcons.More,
                        label = moreContentDescription ?: title,
                        onClick = onMoreClick,
                        tint = mutedColor
                    )
                }
            }
        } else null,
        selected = selected,
        enabled = enabled,
        onClick = {
            if (!selected) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        }
    )
}
