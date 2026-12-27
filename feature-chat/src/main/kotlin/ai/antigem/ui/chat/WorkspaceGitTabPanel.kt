package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.git.GitRepoSnapshot
import ai.antigem.data.git.WorkspaceGitRepository
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Show the last confirmed owner snapshot immediately and start a refresh on workspace entry. */
@Composable
internal fun rememberWorkspaceGitPreview(
    workspacePath: String,
    runtimeId: String?,
    expanded: Boolean,
): Result<GitRepoSnapshot>? {
    val context = LocalContext.current
    val runtimeFlow = remember(context) { RuntimeEnvironments.observeCurrent(context) }
    val selectedRuntime by runtimeFlow.collectAsStateWithLifecycle<RuntimeEnvironment?>(initialValue = remember(context) { RuntimeEnvironments.current(context) })
    val executorRevision by ai.antigem.data.local.LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val runtime = remember(context, selectedRuntime, runtimeId, executorRevision, remote) {
        if (remote) selectedRuntime else runtimeId?.let { RuntimeEnvironments.byId(context, it) }
    }
    val owner = runtime?.let { WorkspaceGitRepository.projectionOwner(context, workspacePath, it) }
    val state = if (owner != null) androidx.compose.runtime.key(owner) {
        val current by remember(owner) { WorkspaceGitRepository.projection.observe(owner) }
            .collectAsStateWithLifecycle(initialValue = WorkspaceGitRepository.projection.states.value[owner])
        current
    } else null
    var requestedOwner by remember { mutableStateOf<ai.antigem.data.git.GitProjectionOwner?>(null) }
    LaunchedEffect(owner, expanded) {
        val boundRuntime = runtime ?: return@LaunchedEffect
        val boundOwner = owner ?: return@LaunchedEffect
        if (!expanded && requestedOwner == boundOwner) return@LaunchedEffect
        requestedOwner = boundOwner
        WorkspaceGitRepository.refreshProjection(context, workspacePath, boundRuntime, owner = boundOwner)
    }
    return state?.snapshot?.let { Result.success(it) } ?: state?.error?.let { Result.failure(it) }
}

/**
 * Compact inline Git & Worktree tab inside the 3-segment workspace popover (`项目 | Git | 环境`).
 */
@Composable
internal fun WorkspaceGitTabPanel(
    preview: Result<GitRepoSnapshot>?,
    onSelectWorktree: (path: String, name: String) -> Unit,
    onOpenWorkbench: (openWorktrees: Boolean) -> Unit,
) {
    val snapshot = preview?.getOrNull()
    val error = preview?.exceptionOrNull()?.let {
        it.message ?: stringResource(R.string.workspace_tab_git_not_repo)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(androidx.compose.runtime.key(snapshot?.repoRoot, snapshot?.repositoryId, snapshot?.ownerScope) { rememberScrollState() })
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when {
            preview == null -> DsLoadingRow(stringResource(R.string.workspace_tab_git_loading))
            error != null -> DsEmptyState(
                icon = DsRoundedIcons.Code,
                title = error.orEmpty(),
                kind = DsEmptyStateKind.INLINE,
            )
            snapshot != null -> {
                val snap = snapshot
                val changeCount = snap.changes.size
                val changes = if (changeCount > 0) stringResource(R.string.workspace_tab_git_changes, changeCount)
                    else stringResource(R.string.workspace_tab_git_clean)
                val summary = buildString {
                    append(snap.branch)
                    if(snap.statusKnown)append(" · $changes")
                    if (snap.ahead > 0) append(" · ↑${snap.ahead}")
                    if (snap.behind > 0) append(" · ↓${snap.behind}")
                }
                DsSectionHeader(
                    title = stringResource(R.string.workspace_tab_git_worktrees, summary),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                if (snap.worktrees.isNotEmpty()) {
                    DsGroupedCard {
                        snap.worktrees.forEachIndexed { idx, wt ->
                            if (idx > 0) DsHairlineDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (!wt.isCurrent&&!wt.prunable) {
                                            val name = wt.path.substringAfterLast('/').ifBlank { wt.branch }
                                            onSelectWorktree(wt.path, name)
                                        }
                                    }
                                    .padding(horizontal = 11.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Code,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = if (wt.isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = wt.branch,
                                            modifier = Modifier.weight(1f, fill = false),
                                            style = AgclioDesign.typography.rowTitle,
                                            fontWeight = if (wt.isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (wt.isMain) stringResource(R.string.workspace_tab_git_primary) else stringResource(R.string.workspace_tab_git_linked),
                                            style = AgclioDesign.typography.monoBadge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(5.dp))
                                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                    Text(
                                        text = wt.path.substringAfterLast('/').ifBlank { wt.path },
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (wt.isCurrent) {
                                    Icon(
                                        imageVector = DsRoundedIcons.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = QuotaGreen,
                                    )
                                } else {
                                    Icon(
                                        imageVector = DsRoundedIcons.Right,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
                DsActionPair(
                    secondaryLabel = stringResource(R.string.workspace_tab_git_create),
                    primaryLabel = if (changeCount > 0) stringResource(R.string.workspace_tab_git_review, changeCount) else stringResource(R.string.workspace_tab_git_open),
                    onSecondary = { onOpenWorkbench(true) },
                    onPrimary = { onOpenWorkbench(!snap.statusKnown) },
                )
            }
        }
    }
}
