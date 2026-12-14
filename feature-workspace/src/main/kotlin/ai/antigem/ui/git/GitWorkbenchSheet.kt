package ai.antigem.ui.git

import ai.antigem.data.git.GitFileChange
import ai.antigem.data.git.GitRepoSnapshot
import ai.antigem.data.git.GitWorktreeEntry
import ai.antigem.data.git.WorkspaceGitRepository
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.checkpoint.DiffBlock
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private enum class GitWorkbenchTab { CHANGES, WORKTREES }

/**
 * Unified Git Workbench sheet (Changes + Diff review + Commit/Push + Parallel Git Worktrees).
 */
@Composable
fun GitWorkbenchSheet(
    workspacePath: String,
    onSelectWorkspace: ((path: String, name: String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableStateOf(GitWorkbenchTab.CHANGES) }
    var snapshot by remember { mutableStateOf<GitRepoSnapshot?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.SUCCESS) }

    var expandedPath by remember { mutableStateOf<String?>(null) }
    val diffCache = remember { mutableStateMapOf<String, String>() }
    var loadingDiffPath by remember { mutableStateOf<String?>(null) }
    var pendingDiscard by remember { mutableStateOf<GitFileChange?>(null) }
    var pendingRemoveWt by remember { mutableStateOf<GitWorktreeEntry?>(null) }

    var commitMsg by remember { mutableStateOf("") }
    var newBranch by remember { mutableStateOf("") }

    suspend fun reload() {
        loading = true
        error = null
        WorkspaceGitRepository.inspect(context, workspacePath)
            .onSuccess {
                snapshot = it
                diffCache.clear()
            }
            .onFailure {
                snapshot = null
                error = it.message ?: "读取 Git 状态失败"
            }
        loading = false
    }

    LaunchedEffect(workspacePath) { reload() }

    DsBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Git 工作台", style = AgclioDesign.typography.pageTitle)
                        snapshot?.let { snap ->
                            val syncTag = buildString {
                                append(snap.branch)
                                if (snap.ahead > 0) append(" · ↑${snap.ahead}")
                                if (snap.behind > 0) append(" · ↓${snap.behind}")
                            }
                            Text(
                                text = syncTag,
                                style = AgclioDesign.typography.monoBadge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(99.dp))
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Text(
                        text = snapshot?.repoRoot ?: workspacePath,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                DsIconButton(
                    icon = DsRoundedIcons.Refresh,
                    label = "刷新 Git 状态",
                    onClick = { scope.launch { notice = null; reload() } },
                    enabled = !loading && !busy,
                )
            }

            // M15 Sliding Selector
            val changeCount = snapshot?.changes?.size ?: 0
            val wtCount = snapshot?.worktrees?.size ?: 0
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(GitWorkbenchTab.CHANGES, "变更 ($changeCount)"),
                    DsSegmentOption(GitWorkbenchTab.WORKTREES, "Worktree ($wtCount)"),
                ),
                selected = activeTab,
                onSelect = { activeTab = it },
                modifier = Modifier.fillMaxWidth(),
                style = DsSlidingSelectorStyle.Soft,
                size = DsSlidingSelectorSize.Compact,
                equalWidth = true,
                dragToSelect = true,
            ) { option, isHighlighted, contentColor ->
                Text(
                    text = option.label,
                    fontSize = 13.sp,
                    fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Medium,
                    color = contentColor,
                    maxLines = 1,
                )
            }

            notice?.let { DsHintBanner(text = it, tone = noticeTone) }

            when {
                loading -> DsLoadingRow("正在读取 Git 仓库状态…")
                error != null -> DsEmptyState(
                    icon = DsRoundedIcons.Code,
                    title = error.orEmpty(),
                    kind = DsEmptyStateKind.INLINE,
                )
                snapshot != null -> {
                    val snap = snapshot!!
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 460.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (activeTab == GitWorkbenchTab.CHANGES) {
                            GitChangesTabContent(
                                snap = snap,
                                expandedPath = expandedPath,
                                diffCache = diffCache,
                                loadingDiffPath = loadingDiffPath,
                                commitMsg = commitMsg,
                                busy = busy,
                                onToggleFile = { change ->
                                    if (expandedPath == change.path) {
                                        expandedPath = null
                                    } else {
                                        expandedPath = change.path
                                        if (change.path !in diffCache) {
                                            loadingDiffPath = change.path
                                            scope.launch {
                                                WorkspaceGitRepository.fileDiff(context, snap.repoRoot, change)
                                                    .onSuccess { diffCache[change.path] = it }
                                                    .onFailure { diffCache[change.path] = it.message ?: "读取 Diff 失败" }
                                                if (loadingDiffPath == change.path) loadingDiffPath = null
                                            }
                                        }
                                    }
                                },
                                onRequestDiscard = { pendingDiscard = it },
                                onCommitMsgChange = { commitMsg = it },
                                onCommit = { push ->
                                    busy = true
                                    notice = null
                                    scope.launch {
                                        WorkspaceGitRepository.commit(context, snap.repoRoot, commitMsg, push)
                                            .onSuccess { msg ->
                                                commitMsg = ""
                                                expandedPath = null
                                                noticeTone = DsStatusTone.SUCCESS
                                                notice = msg
                                                reload()
                                            }
                                            .onFailure { err ->
                                                noticeTone = DsStatusTone.DANGER
                                                notice = err.message ?: "提交失败"
                                            }
                                        busy = false
                                    }
                                },
                            )
                        } else {
                            GitWorktreesTabContent(
                                snap = snap,
                                newBranch = newBranch,
                                busy = busy,
                                canSwitch = onSelectWorkspace != null,
                                onNewBranchChange = { newBranch = it },
                                onSelectWorktree = { wt ->
                                    onSelectWorkspace?.invoke(wt.path, wt.path.substringAfterLast('/').ifBlank { wt.branch })
                                    onDismiss()
                                },
                                onRequestRemove = { pendingRemoveWt = it },
                                onCreateWorktree = {
                                    busy = true
                                    notice = null
                                    scope.launch {
                                        WorkspaceGitRepository.createWorktree(context, snap.repoRoot, newBranch)
                                            .onSuccess { created ->
                                                newBranch = ""
                                                if (onSelectWorkspace != null) {
                                                    onSelectWorkspace.invoke(
                                                        created.path,
                                                        created.path.substringAfterLast('/').ifBlank { created.branch },
                                                    )
                                                    onDismiss()
                                                } else {
                                                    noticeTone = DsStatusTone.SUCCESS
                                                    notice = "已创建隔离 Worktree：${created.branch}"
                                                    reload()
                                                }
                                            }
                                            .onFailure { err ->
                                                noticeTone = DsStatusTone.DANGER
                                                notice = err.message ?: "创建 Worktree 失败"
                                            }
                                        busy = false
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDiscard?.let { change ->
        val root = snapshot?.repoRoot
        DsConfirmDialog(
            title = "丢弃文件改动？",
            message = "将不可逆地还原「${change.path}」的未提交修改。",
            confirmLabel = "丢弃",
            dismissLabel = "取消",
            destructive = true,
            onDismiss = { pendingDiscard = null },
            onConfirm = {
                pendingDiscard = null
                if (root != null) {
                    busy = true
                    scope.launch {
                        WorkspaceGitRepository.discardFile(context, root, change)
                            .onSuccess {
                                if (expandedPath == change.path) expandedPath = null
                                noticeTone = DsStatusTone.SUCCESS
                                notice = "已丢弃 ${change.path.substringAfterLast('/')} 的改动"
                                reload()
                            }
                            .onFailure { err ->
                                noticeTone = DsStatusTone.DANGER
                                notice = err.message ?: "丢弃失败"
                            }
                        busy = false
                    }
                }
            },
        )
    }

    pendingRemoveWt?.let { wt ->
        val root = snapshot?.repoRoot
        DsConfirmDialog(
            title = "移除 Worktree？",
            message = "将移除隔离目录「${wt.path}」（分支 ${wt.branch} 保留）。",
            confirmLabel = "移除",
            dismissLabel = "取消",
            destructive = true,
            onDismiss = { pendingRemoveWt = null },
            onConfirm = {
                pendingRemoveWt = null
                if (root != null) {
                    busy = true
                    scope.launch {
                        WorkspaceGitRepository.removeWorktree(context, root, wt.path)
                            .onSuccess {
                                noticeTone = DsStatusTone.SUCCESS
                                notice = "已移除 Worktree：${wt.branch}"
                                reload()
                            }
                            .onFailure { err ->
                                noticeTone = DsStatusTone.DANGER
                                notice = err.message ?: "移除失败"
                            }
                        busy = false
                    }
                }
            },
        )
    }
}

@Composable
private fun GitChangesTabContent(
    snap: GitRepoSnapshot,
    expandedPath: String?,
    diffCache: Map<String, String>,
    loadingDiffPath: String?,
    commitMsg: String,
    busy: Boolean,
    onToggleFile: (GitFileChange) -> Unit,
    onRequestDiscard: (GitFileChange) -> Unit,
    onCommitMsgChange: (String) -> Unit,
    onCommit: (push: Boolean) -> Unit,
) {
    if (snap.changes.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Check,
            title = "工作区干净，暂无未提交改动",
            kind = DsEmptyStateKind.INLINE,
        )
        return
    }
    DsGroupedCard {
        snap.changes.forEachIndexed { idx, change ->
            if (idx > 0) DsHairlineDivider()
            val isOpen = expandedPath == change.path
            val badgeColor = when (change.status) {
                "A" -> QuotaGreen
                "D" -> QuotaRed
                "?" -> MaterialTheme.colorScheme.primary
                else -> AppColors.warning
            }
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
                            .background(badgeColor.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = change.status,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = badgeColor,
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
                        if (dir.isNotBlank()) {
                            Text(
                                text = dir,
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
                                Text("+${change.additions}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = QuotaGreen)
                            }
                            if (change.deletions > 0) {
                                Text("-${change.deletions}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = QuotaRed)
                            }
                        }
                    }
                    Icon(
                        imageVector = if (isOpen) DsRoundedIcons.Up else DsRoundedIcons.Down,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                DsExpandableContent(expanded = isOpen) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (loadingDiffPath == change.path) {
                            DsLoadingRow("正在加载 Diff…")
                        } else {
                            DiffBlock(diffCache[change.path].orEmpty())
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            DsButton(
                                text = "丢弃此文件改动",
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

    DsGroupedCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DsTextField(
                value = commitMsg,
                onValueChange = onCommitMsgChange,
                label = "提交说明",
                placeholder = "例如 feat: 完善功能",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            DsActionPair(
                secondaryLabel = "仅提交",
                primaryLabel = "提交并推送",
                secondaryEnabled = !busy && commitMsg.isNotBlank(),
                primaryEnabled = !busy && commitMsg.isNotBlank(),
                onSecondary = { onCommit(false) },
                onPrimary = { onCommit(true) },
            )
        }
    }
}

@Composable
private fun GitWorktreesTabContent(
    snap: GitRepoSnapshot,
    newBranch: String,
    busy: Boolean,
    canSwitch: Boolean,
    onNewBranchChange: (String) -> Unit,
    onSelectWorktree: (GitWorktreeEntry) -> Unit,
    onRequestRemove: (GitWorktreeEntry) -> Unit,
    onCreateWorktree: () -> Unit,
) {
    if (snap.worktrees.isNotEmpty()) {
        DsGroupedCard {
            snap.worktrees.forEachIndexed { idx, wt ->
                if (idx > 0) DsHairlineDivider()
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
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (wt.isMain) "主仓" else "隔离",
                                style = AgclioDesign.typography.monoBadge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                            if (wt.isCurrent) {
                                Text(
                                    text = "当前",
                                    style = AgclioDesign.typography.monoBadge,
                                    color = QuotaGreen,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(QuotaGreen.copy(alpha = 0.14f))
                                        .padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                        Text(
                            text = wt.path,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!wt.isCurrent && canSwitch) {
                        DsButton(
                            text = "切换",
                            kind = DsButtonKind.SECONDARY,
                            enabled = !busy,
                            onClick = { onSelectWorktree(wt) },
                        )
                    }
                    if (!wt.isMain) {
                        DsButton(
                            text = "移除",
                            kind = DsButtonKind.DANGER,
                            enabled = !busy,
                            onClick = { onRequestRemove(wt) },
                        )
                    }
                }
            }
        }
    }

    DsGroupedCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("新建隔离 Worktree", style = AgclioDesign.typography.rowTitle)
            DsTextField(
                value = newBranch,
                onValueChange = onNewBranchChange,
                label = "新分支名（或已有分支）",
                placeholder = "例如 feat/git-workbench",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val preview = WorkspaceGitRepository.siblingWorktreePath(
                snap.repoRoot,
                newBranch.ifBlank { "feat-branch" },
            )
            Text(
                text = "同级路径：$preview",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.size(2.dp))
            DsButton(
                text = if (canSwitch) "创建并切换工作区" else "创建隔离 Worktree",
                kind = DsButtonKind.PRIMARY,
                enabled = !busy && WorkspaceGitRepository.isValidBranchName(newBranch),
                onClick = onCreateWorktree,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
