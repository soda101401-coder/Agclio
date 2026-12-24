package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.git.GitRepoSnapshot
import ai.antigem.data.git.WorkspaceGitRepository
import ai.antigem.data.local.sharedBridgeScope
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The runtime instance is a binding epoch, not just a distro ID shared by different executors. */
internal class WorkspaceGitPreviewKey(val runtimeBinding: Any, val path: String) {
    override fun equals(other: Any?): Boolean =
        other is WorkspaceGitPreviewKey && runtimeBinding === other.runtimeBinding && path == other.path

    override fun hashCode(): Int = 31 * System.identityHashCode(runtimeBinding) + path.hashCode()
}

/** Only the current open popover owns one preview. Closed or replaced targets cannot seed a new view. */
@Composable
internal fun rememberWorkspaceGitPreview(
    workspacePath: String,
    runtimeId: String?,
    expanded: Boolean,
    delayMs: Long,
    isGitTabSelected: () -> Boolean,
): Result<GitRepoSnapshot>? {
    val context = LocalContext.current
    val runtimeFlow = remember(context) { RuntimeEnvironments.observeCurrent(context) }
    val selectedRuntime by runtimeFlow.collectAsStateWithLifecycle<RuntimeEnvironment?>(initialValue = null)
    val executorRevision by ai.antigem.data.local.LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val remote=ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val runtime=remember(context,selectedRuntime,runtimeId,executorRevision,remote){
        if(remote) selectedRuntime else runtimeId?.let{RuntimeEnvironments.byId(context,it)}
    }
    val bridgeScope=ai.antigem.data.local.RustPublicServices.sharedBridgeScope()
    val key = runtime?.let { WorkspaceGitPreviewKey(it, workspacePath+"\u0000"+bridgeScope) }
    var result by remember(expanded, key) { mutableStateOf<Result<GitRepoSnapshot>?>(null) }
    LaunchedEffect(expanded, key) {
        val boundRuntime = runtime ?: return@LaunchedEffect
        if (!expanded || key == null) return@LaunchedEffect
        // Let the initial panel motion settle unless the user already opened the Git tab.
        if (delayMs > 0) {
            withTimeoutOrNull(delayMs) { snapshotFlow(isGitTabSelected).first { it } }
        }
        val snapshot = WorkspaceGitRepository.inspect(context, workspacePath, boundRuntime)
        currentCoroutineContext().ensureActive()
        result = snapshot
    }
    return result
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
            .verticalScroll(rememberScrollState())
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
                                            style = AgclioDesign.typography.rowTitle,
                                            fontWeight = if (wt.isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (wt.isMain) stringResource(R.string.workspace_tab_git_primary) else stringResource(R.string.workspace_tab_git_linked),
                                            style = AgclioDesign.typography.monoBadge,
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
