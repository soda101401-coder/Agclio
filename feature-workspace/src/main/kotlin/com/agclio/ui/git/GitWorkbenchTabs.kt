package com.agclio.ui.git

import com.agclio.core.resources.R
import com.agclio.data.git.GitFileChange
import com.agclio.data.git.GitRepoSnapshot
import com.agclio.data.git.GitReviewIdentity
import com.agclio.data.git.GitWorktreeEntry
import com.agclio.data.git.WorkspaceGitRepository
import com.agclio.feature.workspace.R as WorkspaceR
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.ui.checkpoint.DiffBlockPreview
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsReadableForeground
import com.agclio.ui.designsystem.dsSheetContainerColor
import com.agclio.ui.designsystem.dsStatusContentColor
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun GitChangesTabContent(
    snap: GitRepoSnapshot,
    expandedPath: String?,
    diffCache: Map<String, String>,
    loadingDiffPath: String?,
    commitMsg: String,
    busy: Boolean,
    onToggleFile: (GitFileChange) -> Unit,
    onOpenDiff: (path: String, diff: String) -> Unit,
    onRequestDiscard: (GitFileChange) -> Unit,
    onCommitMsgChange: (String) -> Unit,
    onCommit: (push: Boolean) -> Unit,
    readOnly: Boolean = false,
    expandedDiffError: String? = null,
    onCommitStaged: (() -> Unit)? = null,
) {
    if (snap.changes.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Check,
            title = stringResource(R.string.agclio_git_workbench_clean),
            kind = DsEmptyStateKind.INLINE,
        )
        return
    }
    val cardFill = dsSheetContainerColor()
    val addedTextColor = dsReadableForeground(cardFill, dsStatusContentColor(DsStatusTone.SUCCESS))
    val deletedTextColor = dsReadableForeground(cardFill, dsStatusContentColor(DsStatusTone.DANGER))
    Column(Modifier.fillMaxWidth()) {
        snap.changes.forEachIndexed { idx, change ->
            if (idx > 0) DsInsetDivider()
            val isOpen = expandedPath == change.path
            val badgeColor = when (change.status) {
                "A", "?" -> AppColors.current.success
                "D", "U" -> AppColors.current.danger
                "R", "C" -> AppColors.current.info
                else -> AppColors.current.warning
            }
            val badgeTint = badgeColor.copy(alpha = 0.16f)
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleFile(change) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(badgeTint),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = change.status,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = dsReadableForeground(badgeTint.compositeOver(cardFill), badgeColor),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = change.path.substringAfterLast('/'),
                            style = AgclioDesign.typography.rowTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val dir = change.path.substringBeforeLast('/', "")
                        val subtitle = when {
                            !change.oldPath.isNullOrBlank() -> "${change.oldPath} → ${change.path}"
                            dir.isNotBlank() -> dir
                            else -> ""
                        }
                        if (subtitle.isNotBlank()) {
                            Text(
                                text = subtitle,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (change.additions > 0 || change.deletions > 0) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (change.additions > 0) {
                                Text(
                                    "+${change.additions}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = addedTextColor,
                                )
                            }
                            if (change.deletions > 0) {
                                Text(
                                    "-${change.deletions}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = deletedTextColor,
                                )
                            }
                        }
                    }
                    val chevronRotation by AppMotion.disclosureRotation(isOpen)
                    Icon(
                        imageVector = DsRoundedIcons.Right,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(16.dp)
                            .graphicsLayer { rotationZ = chevronRotation },
                    )
                }
                DsExpandableContent(expanded = isOpen) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when {
                            loadingDiffPath == change.path ->
                                DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_diff))
                            expandedPath == change.path && expandedDiffError != null ->
                                DsHintBanner(text = expandedDiffError, tone = DsStatusTone.WARNING)
                            else -> {
                                val diff = diffCache[change.path].orEmpty()
                                DiffBlockPreview(diff = diff, maxLines = 5)
                                if (diff.isNotBlank() && !(readOnly && change.untracked)) {
                                    DsSettingsRow(
                                        title = stringResource(WorkspaceR.string.workspace_git_view_full_diff),
                                        showChevron = true,
                                        onClick = { onOpenDiff(change.path, diff) },
                                    )
                                }
                            }
                        }
                        if (!readOnly) Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            DsButton(
                                text = stringResource(R.string.agclio_git_workbench_discard_file),
                                kind = DsButtonKind.DANGER,
                                enabled = !busy,
                                onClick = { onRequestDiscard(change) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (readOnly) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        DsTextField(
            value = commitMsg,
            onValueChange = onCommitMsgChange,
            label = stringResource(R.string.agclio_git_workbench_commit_message),
            placeholder = stringResource(R.string.agclio_git_workbench_commit_hint),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (snap.changes.any { it.staged } && onCommitStaged != null) {
            DsButton(
                text = stringResource(R.string.git_hunk_commit_staged),
                kind = DsButtonKind.SECONDARY,
                enabled = !busy && commitMsg.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                onClick = onCommitStaged,
            )
        }
        DsActionPair(
            secondaryLabel = stringResource(R.string.agclio_git_workbench_commit_only),
            primaryLabel = stringResource(R.string.agclio_git_workbench_commit_push),
            secondaryEnabled = !busy && commitMsg.isNotBlank(),
            primaryEnabled = !busy && commitMsg.isNotBlank(),
            onSecondary = { onCommit(false) },
            onPrimary = { onCommit(true) },
        )
    }
}

@Composable
internal fun GitWorktreesTabContent(
    snap: GitRepoSnapshot,
    newBranch: String,
    busy: Boolean,
    canSwitch: Boolean,
    onNewBranchChange: (String) -> Unit,
    onSelectWorktree: (GitWorktreeEntry) -> Unit,
    onRequestRemove: (GitWorktreeEntry) -> Unit,
    onCreateWorktree: () -> Unit,
    canReview: Boolean,
    onReviewWorktree: (GitWorktreeEntry) -> Unit,
    onCreateReview: (String) -> Unit,
) {
    if (snap.worktrees.isNotEmpty()) {
        val cardFill = dsSheetContainerColor()
        Column(Modifier.fillMaxWidth()) {
            snap.worktrees.forEachIndexed { idx, wt ->
                if (idx > 0) DsInsetDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = wt.branch,
                                modifier = Modifier.weight(1f, fill = false),
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (wt.isMain) stringResource(R.string.agclio_git_workbench_main_repo) else stringResource(R.string.agclio_git_workbench_isolated),
                                style = AgclioDesign.typography.monoBadge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                            if (wt.isCurrent) {
                                val currentColor = dsStatusContentColor(DsStatusTone.SUCCESS)
                                val currentTint = currentColor.copy(alpha = 0.14f)
                                Text(
                                    text = stringResource(R.string.agclio_git_workbench_current),
                                    style = AgclioDesign.typography.monoBadge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = dsReadableForeground(currentTint.compositeOver(cardFill), currentColor),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(currentTint)
                                        .padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                        val flags = buildList {
                            if (wt.prunable) add(stringResource(R.string.workspace_worktree_missing))
                            if (wt.locked) add(stringResource(R.string.workspace_worktree_locked))
                            if (wt.leases > 0) add(stringResource(R.string.workspace_worktree_leased, wt.leases))
                        }
                        if (flags.isNotEmpty()) {
                            Text(
                                text = flags.joinToString(" · "),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = wt.path,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val reviewBase = GitReviewIdentity.base(wt.path).takeIf { wt.detached || wt.branch.startsWith("detached@") }
                    if (reviewBase != null && canReview) {
                        DsButton(
                            text = stringResource(R.string.git_review_open),
                            kind = DsButtonKind.SECONDARY,
                            enabled = !busy,
                            onClick = { onReviewWorktree(wt) },
                        )
                    } else if (!wt.isCurrent && !wt.prunable && canSwitch) {
                        DsButton(
                            text = stringResource(R.string.agclio_git_workbench_switch),
                            kind = DsButtonKind.SECONDARY,
                            enabled = !busy,
                            onClick = { onSelectWorktree(wt) },
                        )
                    }
                    if (!wt.isMain && !wt.isCurrent && reviewBase == null && !wt.locked && !wt.prunable && wt.leases==0) {
                        DsButton(
                            text = stringResource(R.string.agclio_git_workbench_remove),
                            kind = DsButtonKind.DANGER,
                            enabled = !busy,
                            onClick = { onRequestRemove(wt) },
                        )
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.agclio_git_workbench_create_title), style = AgclioDesign.typography.rowTitle)
        DsTextField(
            value = newBranch,
            onValueChange = onNewBranchChange,
            label = stringResource(R.string.agclio_git_workbench_branch),
            placeholder = stringResource(R.string.agclio_git_workbench_branch_hint),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(stringResource(R.string.workspace_worktree_native_location_hint),style=AgclioDesign.typography.rowSubtitle,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.size(2.dp))
        DsButton(
            text = if (canSwitch) stringResource(R.string.agclio_git_workbench_create_switch) else stringResource(R.string.agclio_git_workbench_create),
            kind = DsButtonKind.PRIMARY,
            enabled = !busy && WorkspaceGitRepository.isValidBranchName(newBranch),
            onClick = onCreateWorktree,
            modifier = Modifier.fillMaxWidth(),
        )
        val base = snap.worktrees.firstOrNull { it.isCurrent }?.head?.takeIf(GitReviewIdentity::validOid)
        if (base != null && canReview) {
            DsButton(
                text = stringResource(R.string.git_review_create),
                kind = DsButtonKind.SECONDARY,
                enabled = !busy,
                onClick = { onCreateReview(base) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.git_review_create_hint),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
