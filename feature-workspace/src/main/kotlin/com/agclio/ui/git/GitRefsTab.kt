package com.agclio.ui.git

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.data.daemon.GitBranchInfo
import com.agclio.data.daemon.GitStashInfo
import com.agclio.data.daemon.GitTagInfo
import com.agclio.data.git.WorkspaceGitRepository
import com.agclio.feature.workspace.R as WorkspaceR
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsCheckbox
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsGroupedListRow
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSlidingSelectorStyle
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsReadableForeground
import com.agclio.ui.designsystem.dsSheetContainerColor
import com.agclio.ui.designsystem.dsStatusContentColor

internal enum class GitRefsSubTab { BRANCHES, TAGS, STASHES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitRefsTabContent(
    currentBranch: String,
    branches: List<GitBranchInfo>,
    tags: List<GitTagInfo>,
    stashes: List<GitStashInfo>,
    loading: Boolean,
    busy: Boolean,
    subTab: GitRefsSubTab,
    onSubTabChange: (GitRefsSubTab) -> Unit,
    onCreateBranch: (String) -> Unit,
    onCheckoutBranch: (String) -> Unit,
    onMergeBranch: (String) -> Unit,
    onRenameBranch: (oldName: String, newName: String) -> Unit,
    onDeleteBranch: (branch: String, force: Boolean) -> Unit,
    onCreateTag: (name: String, message: String) -> Unit,
    onDeleteTag: (String) -> Unit,
    onCreateStash: (String) -> Unit,
    onApplyStash: (String) -> Unit,
    onPopStash: (String) -> Unit,
    onDropStash: (String) -> Unit,
) {
    var selectedBranch by remember { mutableStateOf<GitBranchInfo?>(null) }
    var renamingBranch by remember { mutableStateOf<GitBranchInfo?>(null) }
    var deletingBranch by remember { mutableStateOf<GitBranchInfo?>(null) }
    var selectedTag by remember { mutableStateOf<GitTagInfo?>(null) }
    var selectedStash by remember { mutableStateOf<GitStashInfo?>(null) }
    var droppingStash by remember { mutableStateOf<GitStashInfo?>(null) }
    var showCreateSheet by remember { mutableStateOf<GitRefsSubTab?>(null) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(GitRefsSubTab.BRANCHES, stringResource(WorkspaceR.string.workspace_git_refs_branches)),
                    DsSegmentOption(GitRefsSubTab.TAGS, stringResource(WorkspaceR.string.workspace_git_refs_tags)),
                    DsSegmentOption(GitRefsSubTab.STASHES, stringResource(WorkspaceR.string.workspace_git_refs_stashes)),
                ),
                selected = subTab,
                onSelect = onSubTabChange,
                modifier = Modifier.weight(1f),
                style = DsSlidingSelectorStyle.Soft,
                size = DsSlidingSelectorSize.Compact,
                textStyle = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium),
            )
            DsButton(
                text = stringResource(
                    when (subTab) {
                        GitRefsSubTab.BRANCHES -> WorkspaceR.string.workspace_git_refs_add_branch
                        GitRefsSubTab.TAGS -> WorkspaceR.string.workspace_git_refs_add_tag
                        GitRefsSubTab.STASHES -> WorkspaceR.string.workspace_git_refs_add_stash
                    },
                ),
                kind = DsButtonKind.PRIMARY,
                enabled = !busy,
                onClick = { showCreateSheet = subTab },
            )
        }

        if (loading && branches.isEmpty() && tags.isEmpty() && stashes.isEmpty()) {
            DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_status))
            return@Column
        }

        when (subTab) {
            GitRefsSubTab.BRANCHES -> {
                val locals = branches.filter { !it.isRemote }
                val remotes = branches.filter { it.isRemote }
                if (locals.isEmpty() && remotes.isEmpty()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Code,
                        title = stringResource(WorkspaceR.string.workspace_git_refs_empty_branches),
                        kind = DsEmptyStateKind.INLINE,
                    )
                } else {
                    val cardFill = dsSheetContainerColor()
                    if (locals.isNotEmpty()) {
                        Column(Modifier.fillMaxWidth()) {
                            locals.forEachIndexed { idx, branch ->
                                DsGroupedListRow(index = idx, count = locals.size) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 52.dp)
                                            .clickable(enabled = !busy) { selectedBranch = branch }
                                            .padding(horizontal = 16.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Text(
                                                    text = branch.name,
                                                    style = AgclioDesign.typography.rowTitle,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false),
                                                )
                                                if (branch.isCurrent) {
                                                    val curColor = dsStatusContentColor(DsStatusTone.SUCCESS)
                                                    val curTint = curColor.copy(alpha = 0.14f)
                                                    Text(
                                                        text = stringResource(R.string.agclio_git_workbench_current),
                                                        style = AgclioDesign.typography.monoBadge,
                                                        color = dsReadableForeground(curTint.compositeOver(cardFill), curColor),
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                                            .background(curTint)
                                                            .padding(horizontal = 6.dp, vertical = 1.dp),
                                                    )
                                                }
                                            }
                                            if (branch.head.isNotBlank()) {
                                                Text(
                                                    text = branch.head,
                                                    style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        Text(
                                            text = "···",
                                            style = AgclioDesign.typography.rowTitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (remotes.isNotEmpty()) {
                        Text(
                            text = stringResource(WorkspaceR.string.workspace_git_refs_remote_section),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                        Column(Modifier.fillMaxWidth()) {
                            remotes.forEachIndexed { idx, branch ->
                                DsGroupedListRow(index = idx, count = remotes.size) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 50.dp)
                                            .padding(horizontal = 16.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = branch.name,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (branch.head.isNotBlank()) {
                                            Text(
                                                text = branch.head,
                                                style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            GitRefsSubTab.TAGS -> {
                if (tags.isEmpty()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Code,
                        title = stringResource(WorkspaceR.string.workspace_git_refs_empty_tags),
                        kind = DsEmptyStateKind.INLINE,
                    )
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        tags.forEachIndexed { idx, tag ->
                            DsGroupedListRow(index = idx, count = tags.size) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 52.dp)
                                        .clickable(enabled = !busy) { selectedTag = tag }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = tag.name,
                                            style = AgclioDesign.typography.rowTitle.copy(fontFamily = FontFamily.Monospace),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val meta = listOfNotNull(
                                            tag.shortHash.takeIf(String::isNotBlank),
                                            tag.message.takeIf(String::isNotBlank) ?: formatCompactCommitDate(tag.date).takeIf(String::isNotBlank),
                                        ).joinToString(" · ")
                                        if (meta.isNotBlank()) {
                                            Text(
                                                text = meta,
                                                style = AgclioDesign.typography.rowSubtitle,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Text(
                                        text = "···",
                                        style = AgclioDesign.typography.rowTitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            GitRefsSubTab.STASHES -> {
                if (stashes.isEmpty()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Check,
                        title = stringResource(WorkspaceR.string.workspace_git_refs_empty_stashes),
                        kind = DsEmptyStateKind.INLINE,
                    )
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        stashes.forEachIndexed { idx, stash ->
                            DsGroupedListRow(index = idx, count = stashes.size) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 54.dp)
                                        .clickable(enabled = !busy) { selectedStash = stash }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = stash.message.ifBlank { stash.stashRef },
                                            style = AgclioDesign.typography.rowTitle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val sub = listOfNotNull(
                                            stash.stashRef,
                                            stash.branch.takeIf(String::isNotBlank),
                                            formatCompactCommitDate(stash.date).takeIf(String::isNotBlank),
                                        ).joinToString(" · ")
                                        Text(
                                            text = sub,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = "···",
                                        style = AgclioDesign.typography.rowTitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Branch Action Sheet
    selectedBranch?.let { branch ->
        DsBottomSheet(onDismiss = { selectedBranch = null }, animateContentSize = true) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(text = branch.name, style = AgclioDesign.typography.pageTitle)
                val actions = buildList {
                    if (!branch.isCurrent) {
                        add(Triple(stringResource(WorkspaceR.string.workspace_git_refs_checkout), MaterialTheme.colorScheme.onSurface) {
                            selectedBranch = null; onCheckoutBranch(branch.name)
                        })
                        add(Triple(stringResource(WorkspaceR.string.workspace_git_refs_merge_into, currentBranch), MaterialTheme.colorScheme.primary) {
                            selectedBranch = null; onMergeBranch(branch.name)
                        })
                    }
                    add(Triple(stringResource(WorkspaceR.string.workspace_git_refs_rename), MaterialTheme.colorScheme.onSurface) {
                        selectedBranch = null; renamingBranch = branch
                    })
                    if (!branch.isCurrent) {
                        add(Triple(stringResource(WorkspaceR.string.workspace_git_refs_delete_branch), dsStatusContentColor(DsStatusTone.DANGER)) {
                            selectedBranch = null; deletingBranch = branch
                        })
                    }
                }
                Column(Modifier.fillMaxWidth()) {
                    actions.forEachIndexed { idx, (label, tint, action) ->
                        DsGroupedListRow(index = idx, count = actions.size) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .clickable(onClick = action)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(text = label, style = AgclioDesign.typography.rowTitle, color = tint)
                            }
                        }
                    }
                }
            }
        }
    }

    // Rename Branch Sheet
    renamingBranch?.let { branch ->
        var nextName by remember(branch.name) { mutableStateOf(branch.name) }
        DsBottomSheet(onDismiss = { renamingBranch = null }, animateContentSize = true) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(text = stringResource(WorkspaceR.string.workspace_git_refs_rename), style = AgclioDesign.typography.pageTitle)
                DsTextField(
                    value = nextName,
                    onValueChange = { nextName = it },
                    label = stringResource(R.string.agclio_git_workbench_branch),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DsButton(
                    text = stringResource(WorkspaceR.string.workspace_git_refs_save),
                    kind = DsButtonKind.PRIMARY,
                    enabled = !busy && WorkspaceGitRepository.isValidBranchName(nextName) && nextName.trim() != branch.name,
                    onClick = {
                        val target = nextName.trim()
                        renamingBranch = null
                        onRenameBranch(branch.name, target)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    // Delete Branch Sheet (with optional -D force toggle)
    deletingBranch?.let { branch ->
        var forceDelete by remember(branch.name) { mutableStateOf(false) }
        DsBottomSheet(onDismiss = { deletingBranch = null }, animateContentSize = true) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(text = stringResource(WorkspaceR.string.workspace_git_refs_delete_branch), style = AgclioDesign.typography.pageTitle)
                Text(
                    text = stringResource(WorkspaceR.string.workspace_git_refs_delete_branch_msg, branch.name),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { forceDelete = !forceDelete },
                ) {
                    DsCheckbox(checked = forceDelete, onCheckedChange = { forceDelete = it })
                    Text(
                        text = stringResource(WorkspaceR.string.workspace_git_refs_force_delete),
                        style = AgclioDesign.typography.rowTitle,
                    )
                }
                DsButton(
                    text = stringResource(WorkspaceR.string.workspace_git_refs_delete_branch),
                    kind = DsButtonKind.DANGER,
                    enabled = !busy,
                    onClick = {
                        val force = forceDelete
                        deletingBranch = null
                        onDeleteBranch(branch.name, force)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    // Delete Tag Confirm
    selectedTag?.let { tag ->
        DsConfirmDialog(
            title = stringResource(WorkspaceR.string.workspace_git_refs_delete_tag),
            message = stringResource(WorkspaceR.string.workspace_git_refs_delete_tag_msg, tag.name),
            confirmLabel = stringResource(WorkspaceR.string.workspace_git_refs_delete_tag),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { selectedTag = null },
            onConfirm = {
                selectedTag = null
                onDeleteTag(tag.name)
            },
        )
    }

    // Stash Action Sheet
    selectedStash?.let { stash ->
        DsBottomSheet(onDismiss = { selectedStash = null }, animateContentSize = true) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(text = stash.stashRef, style = AgclioDesign.typography.pageTitle.copy(fontFamily = FontFamily.Monospace))
                if (stash.message.isNotBlank()) {
                    Text(
                        text = stash.message,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val actions = listOf(
                    Triple(stringResource(WorkspaceR.string.workspace_git_refs_stash_apply), MaterialTheme.colorScheme.onSurface) {
                        selectedStash = null; onApplyStash(stash.stashRef)
                    },
                    Triple(stringResource(WorkspaceR.string.workspace_git_refs_stash_pop), MaterialTheme.colorScheme.primary) {
                        selectedStash = null; onPopStash(stash.stashRef)
                    },
                    Triple(stringResource(WorkspaceR.string.workspace_git_refs_stash_drop), dsStatusContentColor(DsStatusTone.DANGER)) {
                        selectedStash = null; droppingStash = stash
                    },
                )
                Column(Modifier.fillMaxWidth()) {
                    actions.forEachIndexed { idx, (label, tint, action) ->
                        DsGroupedListRow(index = idx, count = actions.size) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .clickable(onClick = action)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(text = label, style = AgclioDesign.typography.rowTitle, color = tint)
                            }
                        }
                    }
                }
            }
        }
    }

    droppingStash?.let { stash ->
        DsConfirmDialog(
            title = stringResource(WorkspaceR.string.workspace_git_refs_stash_drop),
            message = stringResource(WorkspaceR.string.workspace_git_refs_stash_drop_msg, stash.stashRef),
            confirmLabel = stringResource(WorkspaceR.string.workspace_git_refs_stash_drop),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { droppingStash = null },
            onConfirm = {
                droppingStash = null
                onDropStash(stash.stashRef)
            },
        )
    }

    // Create Branch / Tag / Stash Sheet
    showCreateSheet?.let { mode ->
        var primaryText by remember(mode) { mutableStateOf("") }
        var secondaryText by remember(mode) { mutableStateOf("") }
        DsBottomSheet(onDismiss = { showCreateSheet = null }, animateContentSize = true) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(
                        when (mode) {
                            GitRefsSubTab.BRANCHES -> WorkspaceR.string.workspace_git_graph_create_branch
                            GitRefsSubTab.TAGS -> WorkspaceR.string.workspace_git_graph_create_tag
                            GitRefsSubTab.STASHES -> WorkspaceR.string.workspace_git_refs_add_stash
                        },
                    ),
                    style = AgclioDesign.typography.pageTitle,
                )
                when (mode) {
                    GitRefsSubTab.BRANCHES -> {
                        DsTextField(
                            value = primaryText,
                            onValueChange = { primaryText = it },
                            label = stringResource(R.string.agclio_git_workbench_branch),
                            placeholder = stringResource(WorkspaceR.string.workspace_git_refs_new_branch_hint),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        DsButton(
                            text = stringResource(WorkspaceR.string.workspace_git_refs_create),
                            kind = DsButtonKind.PRIMARY,
                            enabled = !busy && WorkspaceGitRepository.isValidBranchName(primaryText),
                            onClick = {
                                val name = primaryText.trim()
                                showCreateSheet = null
                                onCreateBranch(name)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    GitRefsSubTab.TAGS -> {
                        DsTextField(
                            value = primaryText,
                            onValueChange = { primaryText = it },
                            label = stringResource(WorkspaceR.string.workspace_git_refs_new_tag_name),
                            placeholder = stringResource(WorkspaceR.string.workspace_git_refs_new_tag_hint),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        DsTextField(
                            value = secondaryText,
                            onValueChange = { secondaryText = it },
                            label = stringResource(WorkspaceR.string.workspace_git_refs_new_tag_msg),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        DsButton(
                            text = stringResource(WorkspaceR.string.workspace_git_refs_create),
                            kind = DsButtonKind.PRIMARY,
                            enabled = !busy && WorkspaceGitRepository.isValidBranchName(primaryText),
                            onClick = {
                                val name = primaryText.trim()
                                val msg = secondaryText.trim()
                                showCreateSheet = null
                                onCreateTag(name, msg)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    GitRefsSubTab.STASHES -> {
                        DsTextField(
                            value = primaryText,
                            onValueChange = { primaryText = it },
                            label = stringResource(WorkspaceR.string.workspace_git_refs_new_stash_msg),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        DsButton(
                            text = stringResource(WorkspaceR.string.workspace_git_refs_save),
                            kind = DsButtonKind.PRIMARY,
                            enabled = !busy,
                            onClick = {
                                val msg = primaryText.trim()
                                showCreateSheet = null
                                onCreateStash(msg)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
