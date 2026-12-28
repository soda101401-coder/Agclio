package com.agclio.ui.git

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.agclio.data.daemon.GitActionResult
import com.agclio.data.daemon.GitApiClient
import com.agclio.data.daemon.GitBranchInfo
import com.agclio.data.daemon.GitCommitLog
import com.agclio.data.daemon.GitRefsApiClient
import com.agclio.data.daemon.GitStashInfo
import com.agclio.data.daemon.GitTagInfo
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RustPublicServices
import com.agclio.feature.workspace.R as WorkspaceR
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal const val GIT_GRAPH_PAGE_SIZE = 40

@Stable
internal class GitHistoryRefsState {
    var commits by mutableStateOf<List<GitCommitLog>>(emptyList())
    var hasMoreCommits by mutableStateOf(false)
    var showAllBranches by mutableStateOf(true)
    var loadingCommits by mutableStateOf(false)

    var branches by mutableStateOf<List<GitBranchInfo>>(emptyList())
    var tags by mutableStateOf<List<GitTagInfo>>(emptyList())
    var stashes by mutableStateOf<List<GitStashInfo>>(emptyList())
    var loadingRefs by mutableStateOf(false)
    var refsSubTab by mutableStateOf(GitRefsSubTab.BRANCHES)

    private fun connection(runtime: RuntimeEnvironment) =
        RustPublicServices.GitConnection(RustPublicServices.gitConnectionScope(runtime.id), runtime.id)

    suspend fun refreshCommits(
        repoRoot: String,
        runtime: RuntimeEnvironment,
        reset: Boolean = true,
        isCurrent: () -> Boolean,
    ): Result<Unit> {
        val skip = if (reset) 0 else commits.size
        loadingCommits = true
        return try {
            val res = GitApiClient.getLogResult(
                projectPath = repoRoot,
                limit = GIT_GRAPH_PAGE_SIZE,
                skip = skip,
                connection = connection(runtime),
                all = showAllBranches,
            )
            res.map { page ->
                if (isCurrent()) {
                    commits = if (reset) page else (commits + page).distinctBy(GitCommitLog::hash)
                    hasMoreCommits = page.size >= GIT_GRAPH_PAGE_SIZE
                }
            }
        } finally {
            if (isCurrent()) loadingCommits = false
        }
    }

    suspend fun refreshRefs(
        repoRoot: String,
        runtime: RuntimeEnvironment,
        isCurrent: () -> Boolean,
    ): Result<Unit> {
        loadingRefs = true
        return try {
            val conn = connection(runtime)
            coroutineScope {
                val bDef = async { GitApiClient.getBranchesResult(repoRoot, conn) }
                val tDef = async { GitRefsApiClient.getTagsResult(repoRoot, conn) }
                val sDef = async { GitRefsApiClient.getStashesResult(repoRoot, conn) }
                val bRes = bDef.await()
                val tRes = tDef.await()
                val sRes = sDef.await()
                if (isCurrent()) {
                    bRes.onSuccess { branches = it }
                    tRes.onSuccess { tags = it }
                    sRes.onSuccess { stashes = it }
                }
                bRes.exceptionOrNull()?.let { return@coroutineScope Result.failure(it) }
                tRes.exceptionOrNull()?.let { return@coroutineScope Result.failure(it) }
                sRes.exceptionOrNull()?.let { return@coroutineScope Result.failure(it) }
                Result.success(Unit)
            }
        } finally {
            if (isCurrent()) loadingRefs = false
        }
    }

    suspend fun runMutation(
        runtime: RuntimeEnvironment,
        block: suspend (RustPublicServices.GitConnection) -> GitActionResult,
    ): GitActionResult = block(connection(runtime))
}

/**
 * Pull-to-refresh container using Agclio's signature [DsBlockScanIndicator] (no circular spinner).
 */
@Composable
internal fun GitPullToRefreshContainer(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val triggerPx = with(density) { 56.dp.toPx() }
    val maxPullPx = with(density) { 72.dp.toPx() }
    var pullPx by remember { mutableFloatStateOf(0f) }

    val connection = remember(refreshing, triggerPx, maxPullPx, onRefresh) {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput && !refreshing && available.y > 0f) {
                    val delta = available.y * 0.45f
                    pullPx = (pullPx + delta).coerceIn(0f, maxPullPx)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && pullPx > 0f && available.y < 0f) {
                    val next = (pullPx + available.y * 0.5f).coerceAtLeast(0f)
                    val consumedY = next - pullPx
                    pullPx = next
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (pullPx >= triggerPx && !refreshing) {
                    onRefresh()
                }
                pullPx = 0f
                return Velocity.Zero
            }
        }
    }

    val indicatorHeight by animateDpAsState(
        targetValue = when {
            refreshing -> 34.dp
            pullPx > 4f -> with(density) { pullPx.toDp() }.coerceAtMost(44.dp)
            else -> 0.dp
        },
        label = "git_pull_refresh_height",
    )

    Column(modifier = modifier.fillMaxWidth().nestedScroll(connection)) {
        if (indicatorHeight > 0.dp) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(indicatorHeight),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    DsBlockScanIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        blockCount = 4,
                        blockWidth = 5.dp,
                        blockHeight = 7.dp,
                        blockSpacing = 3.dp,
                        lift = 2.dp,
                        cornerRadius = 1.5.dp,
                    )
                    Text(
                        text = stringResource(
                            when {
                                refreshing -> WorkspaceR.string.workspace_git_syncing
                                pullPx >= triggerPx -> WorkspaceR.string.workspace_git_release_to_refresh
                                else -> WorkspaceR.string.workspace_git_pull_to_refresh
                            },
                        ),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        content()
    }
}

@Composable
internal fun GitWorkbenchGraphSection(
    repoRoot: String,
    historyRefs: GitHistoryRefsState,
    busy: Boolean,
    onLoadMore: () -> Unit,
    onOpenCommitFileDiff: (hash: String, path: String) -> Unit,
    onMutate: (suspend (RustPublicServices.GitConnection) -> GitActionResult) -> Unit,
) {
    GitGraphTabContent(
        repoRoot = repoRoot,
        commits = historyRefs.commits,
        loading = historyRefs.loadingCommits,
        hasMore = historyRefs.hasMoreCommits,
        showAllBranches = historyRefs.showAllBranches,
        busy = busy,
        onToggleAllBranches = { historyRefs.showAllBranches = !historyRefs.showAllBranches },
        onLoadMore = onLoadMore,
        onCreateBranchFromCommit = { name, hash ->
            onMutate { conn -> GitRefsApiClient.checkoutBranchDetailed(repoRoot, name, create = true, startPoint = hash, connection = conn) }
        },
        onCreateTagFromCommit = { name, msg, hash ->
            onMutate { conn -> GitRefsApiClient.createTag(repoRoot, name, target = hash, message = msg, connection = conn) }
        },
        onOpenCommitFileDiff = onOpenCommitFileDiff,
    )
}

@Composable
internal fun GitWorkbenchRefsSection(
    repoRoot: String,
    currentBranch: String,
    historyRefs: GitHistoryRefsState,
    busy: Boolean,
    onMutate: (suspend (RustPublicServices.GitConnection) -> GitActionResult) -> Unit,
) {
    GitRefsTabContent(
        currentBranch = currentBranch,
        branches = historyRefs.branches,
        tags = historyRefs.tags,
        stashes = historyRefs.stashes,
        loading = historyRefs.loadingRefs,
        busy = busy,
        subTab = historyRefs.refsSubTab,
        onSubTabChange = { historyRefs.refsSubTab = it },
        onCreateBranch = { name -> onMutate { conn -> GitRefsApiClient.checkoutBranchDetailed(repoRoot, name, create = true, connection = conn) } },
        onCheckoutBranch = { name -> onMutate { conn -> GitRefsApiClient.checkoutBranchDetailed(repoRoot, name, create = false, connection = conn) } },
        onMergeBranch = { name -> onMutate { conn -> GitRefsApiClient.mergeBranch(repoRoot, name, connection = conn) } },
        onRenameBranch = { oldName, newName -> onMutate { conn -> GitRefsApiClient.renameBranch(repoRoot, oldName, newName, connection = conn) } },
        onDeleteBranch = { branch, force -> onMutate { conn -> GitRefsApiClient.deleteBranch(repoRoot, branch, force = force, connection = conn) } },
        onCreateTag = { name, msg -> onMutate { conn -> GitRefsApiClient.createTag(repoRoot, name, message = msg, connection = conn) } },
        onDeleteTag = { name -> onMutate { conn -> GitRefsApiClient.deleteTag(repoRoot, name, connection = conn) } },
        onCreateStash = { msg -> onMutate { conn -> GitRefsApiClient.stashPush(repoRoot, msg, connection = conn) } },
        onApplyStash = { ref -> onMutate { conn -> GitRefsApiClient.stashApply(repoRoot, ref, connection = conn) } },
        onPopStash = { ref -> onMutate { conn -> GitRefsApiClient.stashPopRef(repoRoot, ref, connection = conn) } },
        onDropStash = { ref -> onMutate { conn -> GitRefsApiClient.stashDrop(repoRoot, ref, connection = conn) } },
    )
}
