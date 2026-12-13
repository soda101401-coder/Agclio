package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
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
    /** Extra items at the bottom of the list (the Antigravity cloud projects). */
    cloudSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = null,
    /** A cloud project is picked: no local choice shows as selected. */
    cloudSelected: Boolean = false,
    editable: Boolean = true,
    allowNoWorkspace: Boolean = true,
    workingDirectoryContent: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        containerColor = dsGroupedCanvasColor(),
        imePadding = true
    ) {
        ProjectPickerSheetBody(
            projects = projects,
            activeProject = activeProject,
            onSelectProject = onSelectProject,
            onBrowseFolder = onBrowseFolder,
            onCloneRepo = onCloneRepo,
            onCreateCloud = onCreateCloud,
            onManageWorkspaces = onManageWorkspaces,
            onOpenProjectInstructions = onOpenProjectInstructions,
            cloudSection = cloudSection,
            cloudSelected = cloudSelected,
            editable = editable,
            allowNoWorkspace = allowNoWorkspace,
            workingDirectoryContent = workingDirectoryContent,
            onDismiss = onDismiss
        )
    }
}

@Composable
private fun ProjectPickerSheetBody(
    projects: List<ProjectItem>,
    activeProject: ProjectItem?,
    onSelectProject: (ProjectItem?) -> Boolean,
    onBrowseFolder: () -> Unit,
    onCloneRepo: (() -> Unit)?,
    onCreateCloud: (() -> Unit)?,
    onManageWorkspaces: (() -> Unit)?,
    onOpenProjectInstructions: ((ProjectItem) -> Unit)?,
    cloudSection: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)?,
    cloudSelected: Boolean,
    editable: Boolean,
    allowNoWorkspace: Boolean,
    workingDirectoryContent: (@Composable () -> Unit)?,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val openFolderLabel = stringResource(R.string.workspace_picker_open_folder)
    val gitRepoLabel = stringResource(R.string.workspace_picker_git_repo)
    val createCloudLabel = stringResource(R.string.workspace_picker_create_cloud)
    val manageLabel = stringResource(R.string.workspace_picker_manage)
    val addActions = buildList<Triple<ImageVector, String, () -> Unit>> {
        if (editable) add(Triple(DsRoundedIcons.FolderOpen, "$openFolderLabel…", onBrowseFolder))
        onCloneRepo?.takeIf { editable }?.let { add(Triple(DsRoundedIcons.Download, "$gitRepoLabel…", it)) }
        onCreateCloud?.let { add(Triple(DsRoundedIcons.Cloud, "$createCloudLabel…", it)) }
    }
    var showAddSubmenu by remember { mutableStateOf(false) }
    BackHandler(enabled = showAddSubmenu) { showAddSubmenu = false }

    DsMorphingContent(
        targetState = showAddSubmenu,
        direction = { from, to -> if (to && !from) 1 else if (!to && from) -1 else 0 },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg)
            .padding(bottom = AgclioDesign.spacing.lg),
        label = "workspacePickerSheetSubmenu"
    ) { inAddMenu ->
        if (inAddMenu) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsSheetHeader(
                    title = stringResource(R.string.workspace_picker_add),
                    leading = {
                        DsIconButton(
                            icon = DsRoundedIcons.Back,
                            label = stringResource(android.R.string.cancel),
                            onClick = { showAddSubmenu = false },
                            tint = colors.onSurface
                        )
                    }
                )
                DsGroupedCard(contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                    addActions.forEachIndexed { idx, (icon, label, action) ->
                        if (idx > 0) DsHairlineDivider(Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                        DsActionItem(
                            text = {
                                Text(
                                    text = label,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            leadingIcon = { Icon(icon, null, tint = colors.onSurfaceVariant) },
                            onClick = {
                                showAddSubmenu = false
                                onDismiss()
                                action()
                            }
                        )
                    }
                }
            }
        } else {
            val listedProjects = if (activeProject != null && projects.none { it.path == activeProject.path })
                listOf(activeProject) + projects else projects
            val projectInstructionsLabel = stringResource(R.string.project_context_title)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsSheetHeader(
                    title = stringResource(R.string.workspace_picker_title),
                    subtitle = if (!editable) stringResource(R.string.workspace_picker_bound) else null
                )
                LazyColumn(
                    modifier = Modifier.weight(1f, fill = false).fillMaxWidth().selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    contentPadding = PaddingValues(bottom = 2.dp)
                ) {
                    if (workingDirectoryContent != null) {
                        item(key = "sheet_working_directory") {
                            DsGroupedCard(contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
                                workingDirectoryContent()
                            }
                        }
                    }
                    if (listedProjects.isNotEmpty() || allowNoWorkspace) {
                        item(key = "sheet_local_workspaces") {
                            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                                if (listedProjects.isNotEmpty()) {
                                    DsSectionHeader(title = stringResource(R.string.workspace_picker_local))
                                }
                                DsGroupedCard(contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                                    listedProjects.forEachIndexed { index, project ->
                                        WorkspacePickerRow(
                                            title = project.name.ifBlank { File(project.path).name.ifBlank { project.path } },
                                            description = null,
                                            icon = DsRoundedIcons.Folder,
                                            selected = !cloudSelected && activeProject?.path == project.path,
                                            index = index,
                                            count = listedProjects.size,
                                            enabled = true,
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
                                    if (allowNoWorkspace) {
                                        if (listedProjects.isNotEmpty()) {
                                            DsHairlineDivider(Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                        }
                                        WorkspacePickerRow(
                                            title = stringResource(R.string.workspace_picker_none),
                                            description = null,
                                            icon = DsRoundedIcons.FolderOff,
                                            selected = !cloudSelected && activeProject?.path.isNullOrBlank(),
                                            index = 0,
                                            count = 1,
                                            enabled = true
                                        ) {
                                            if (onSelectProject(null)) onDismiss()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (cloudSection != null) {
                        cloudSection.invoke(this)
                    }
                    if (addActions.isNotEmpty() || onManageWorkspaces != null) {
                        item(key = "sheet_workspace_actions") {
                            DsGroupedCard(contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                                when {
                                    addActions.size > 1 -> {
                                        DsActionItem(
                                            text = {
                                                Text(
                                                    text = stringResource(R.string.workspace_picker_add),
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            leadingIcon = { Icon(DsRoundedIcons.Add, null, tint = colors.onSurfaceVariant) },
                                            trailingIcon = {
                                                Icon(
                                                    DsRoundedIcons.Right,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(AgclioDesign.iconSizes.md),
                                                    tint = colors.onSurfaceVariant
                                                )
                                            },
                                            onClick = { showAddSubmenu = true }
                                        )
                                    }
                                    addActions.size == 1 -> {
                                        val (icon, label, action) = addActions.first()
                                        DsActionItem(
                                            text = {
                                                Text(
                                                    text = label,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            leadingIcon = { Icon(icon, null, tint = colors.onSurfaceVariant) },
                                            onClick = { onDismiss(); action() }
                                        )
                                    }
                                }
                                onManageWorkspaces?.let { manage ->
                                    if (addActions.isNotEmpty()) {
                                        DsHairlineDivider(Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                                    }
                                    DsActionItem(
                                        text = {
                                            Text(
                                                text = "$manageLabel…",
                                                fontWeight = FontWeight.Medium,
                                                color = colors.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        leadingIcon = { Icon(DsRoundedIcons.Settings, null, tint = colors.onSurfaceVariant) },
                                        trailingIcon = {
                                            Icon(
                                                DsRoundedIcons.Right,
                                                contentDescription = null,
                                                modifier = Modifier.size(AgclioDesign.iconSizes.md),
                                                tint = colors.onSurfaceVariant
                                            )
                                        },
                                        onClick = { onDismiss(); manage() }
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
fun ProjectPickerContent(
    projects: List<ProjectItem>,
    activeProject: ProjectItem?,
    onSelectProject: (ProjectItem?) -> Boolean,
    onBrowseFolder: () -> Unit,
    onCloneRepo: (() -> Unit)? = null,
    onCreateCloud: (() -> Unit)? = null,
    onManageWorkspaces: (() -> Unit)? = null,
    onOpenProjectInstructions: ((ProjectItem) -> Unit)? = null,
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
    val addActions = buildList<Triple<ImageVector, String, () -> Unit>> {
        if (editable) add(Triple(DsRoundedIcons.FolderOpen, "$openFolderLabel…", onBrowseFolder))
        onCloneRepo?.takeIf { editable }?.let { add(Triple(DsRoundedIcons.Download, "$gitRepoLabel…", it)) }
        onCreateCloud?.let { add(Triple(DsRoundedIcons.Cloud, "$createCloudLabel…", it)) }
    }
    var showAddSubmenu by remember { mutableStateOf(false) }

    DsMorphingContent(
        targetState = showAddSubmenu,
        direction = { from, to -> if (to && !from) 1 else if (!to && from) -1 else 0 },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        label = "workspacePickerContentSubmenu"
    ) { inAddMenu ->
        if (inAddMenu) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    DsIconButton(
                        icon = DsRoundedIcons.Back,
                        label = stringResource(android.R.string.cancel),
                        onClick = { showAddSubmenu = false },
                        tint = colors.onSurface
                    )
                    Text(
                        text = stringResource(R.string.workspace_picker_add),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                }
                DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                addActions.forEach { (icon, label, action) ->
                    DsActionItem(
                        text = {
                            Text(
                                text = label,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingIcon = { Icon(icon, null, tint = colors.onSurfaceVariant) },
                        onClick = {
                            showAddSubmenu = false
                            onDismiss()
                            action()
                        }
                    )
                }
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
        if (!inline) {
            Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.workspace_picker_title), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = colors.onSurface,
                    modifier = Modifier.weight(1f)
                )
                DsIconButton(
                    icon = DsIconKind.Close.vector,
                    label = stringResource(R.string.accounts_ui_close),
                    onClick = onDismiss,
                    tint = colors.onSurfaceVariant
                )
            }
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
            if (listedProjects.isNotEmpty()) item(key = "local_header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsSectionHeader(
                        title = stringResource(R.string.workspace_picker_local),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            itemsIndexed(listedProjects, key = { _, project -> project.path }) { index, project ->
                val projectInstructionsLabel = stringResource(R.string.project_context_title)
                WorkspacePickerRow(
                    title = project.name.ifBlank { File(project.path).name.ifBlank { project.path } },
                    description = null, icon = DsRoundedIcons.Folder,
                    selected = !cloudSelected && activeProject?.path == project.path,
                    index = index, count = listedProjects.size, enabled = true,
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
                item(key = "cloud_spacer") { Spacer(Modifier.height(6.dp)) }
                cloudSection.invoke(this)
            }
            if (allowNoWorkspace) item(key = "local_none") {
                WorkspacePickerRow(
                    title = stringResource(R.string.workspace_picker_none),
                    description = null, icon = DsRoundedIcons.FolderOff,
                    selected = !cloudSelected && activeProject?.path.isNullOrBlank(), index = 0, count = 1,
                    enabled = true
                ) {
                    if (onSelectProject(null)) onDismiss()
                }
            }
        }
        if (addActions.isNotEmpty() || onManageWorkspaces != null) {
            DsHairlineDivider(Modifier.padding(vertical = 4.dp))
            when {
                addActions.size > 1 -> {
                    DsActionItem(
                        text = {
                            Text(
                                text = stringResource(R.string.workspace_picker_add),
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingIcon = { Icon(DsRoundedIcons.Add, null, tint = colors.onSurfaceVariant) },
                        trailingIcon = {
                            Icon(
                                DsRoundedIcons.Right,
                                contentDescription = null,
                                modifier = Modifier.size(AgclioDesign.iconSizes.md),
                                tint = colors.onSurfaceVariant
                            )
                        },
                        onClick = { showAddSubmenu = true }
                    )
                }
                addActions.size == 1 -> {
                    val (icon, label, action) = addActions.first()
                    DsActionItem(
                        text = {
                            Text(
                                text = label,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingIcon = { Icon(icon, null, tint = colors.onSurfaceVariant) },
                        onClick = { onDismiss(); action() }
                    )
                }
            }
            onManageWorkspaces?.let { manage ->
                DsActionItem(
                    text = {
                        Text(
                            text = "$manageLabel…",
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = { Icon(DsRoundedIcons.Settings, null, tint = colors.onSurfaceVariant) },
                    trailingIcon = {
                        Icon(
                            DsRoundedIcons.Right,
                            contentDescription = null,
                            modifier = Modifier.size(AgclioDesign.iconSizes.md),
                            tint = colors.onSurfaceVariant
                        )
                    },
                    onClick = { onDismiss(); manage() }
                )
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
                            modifier = Modifier.size(AgclioDesign.iconSizes.md),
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
