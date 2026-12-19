package ai.antigem.ui.git

import ai.antigem.core.resources.R

import ai.antigem.data.git.GitDetachedReviewRepository
import ai.antigem.data.git.GitReviewIdentity
import ai.antigem.data.git.GitFileChange
import ai.antigem.data.git.GitInspectException
import ai.antigem.data.git.GitRepoSnapshot
import ai.antigem.data.git.GitWorktreeEntry
import ai.antigem.data.git.WorkspaceGitRepository
import ai.antigem.data.local.SharedProjectGitScope
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.checkpoint.DiffBlock
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsReadableForeground
import ai.antigem.ui.designsystem.dsStatusContentColor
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class GitWorkbenchTab { CHANGES, WORKTREES }

private enum class GitWorkbenchErrorKind {
    RUNTIME_MISSING,
    GIT_CLI_MISSING,
    NOT_REPO,
    OTHER,
}

private fun classifyGitWorkbenchError(throwable: Throwable?): Pair<GitWorkbenchErrorKind, String?> {
    if (throwable == null) return GitWorkbenchErrorKind.OTHER to null
    return when (throwable) {
        is GitInspectException.RuntimeMissing -> GitWorkbenchErrorKind.RUNTIME_MISSING to throwable.rawDetail
        is GitInspectException.GitCliMissing -> GitWorkbenchErrorKind.GIT_CLI_MISSING to throwable.rawDetail
        is GitInspectException.NotRepository -> GitWorkbenchErrorKind.NOT_REPO to throwable.rawDetail
        else -> {
            val raw = throwable.message.orEmpty()
            val lower = raw.lowercase()
            val kind = when {
                lower.contains("not installed") ||
                    lower.contains("linux environment is missing") ||
                    lower.contains("unavailable") -> GitWorkbenchErrorKind.RUNTIME_MISSING
                lower.contains("executable not found") ||
                    lower.contains("git: not found") ||
                    lower.contains("no such file") -> GitWorkbenchErrorKind.GIT_CLI_MISSING
                lower.contains("not a git repository") -> GitWorkbenchErrorKind.NOT_REPO
                else -> GitWorkbenchErrorKind.OTHER
            }
            kind to raw.ifBlank { null }
        }
    }
}

/**
 * Unified Git Workbench sheet (Changes + Diff review + Commit/Push + Parallel Git Worktrees).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitWorkbenchSheet(
    workspacePath: String,
    openWorktreesInitially: Boolean = false,
    onSelectWorkspace: ((path: String, name: String) -> Boolean)? = null,
    isTargetCurrent: () -> Boolean = { true },
    boundRuntime: RuntimeEnvironment? = null,
    onInstallRuntime: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeTab by remember(openWorktreesInitially) {
        mutableStateOf(if (openWorktreesInitially) GitWorkbenchTab.WORKTREES else GitWorkbenchTab.CHANGES)
    }
    var snapshot by remember { mutableStateOf<GitRepoSnapshot?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var errorKind by remember { mutableStateOf<GitWorkbenchErrorKind?>(null) }
    var errorRawDetail by remember { mutableStateOf<String?>(null) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.SUCCESS) }

    var expandedPath by remember { mutableStateOf<String?>(null) }
    val diffCache = remember { mutableStateMapOf<String, String>() }
    var loadingDiffPath by remember { mutableStateOf<String?>(null) }
    var pendingDiscard by remember { mutableStateOf<GitFileChange?>(null) }
    var pendingRemoveWt by remember { mutableStateOf<GitWorktreeEntry?>(null) }
    var reviewScope by remember(workspacePath) { mutableStateOf<SharedProjectGitScope?>(null) }
    var review by remember(workspacePath) { mutableStateOf<GitDetachedReviewRepository.Review?>(null) }

    var commitMsg by remember { mutableStateOf("") }
    var newBranch by remember { mutableStateOf("") }

    fun runtime() = boundRuntime ?: RuntimeEnvironments.current(context)

    suspend fun reload() {
        if (!isTargetCurrent()) return
        loading = true
        error = null
        errorKind = null
        errorRawDetail = null
        diagnosticsExpanded = false
        val capturedReviewScope = withContext(Dispatchers.IO) {
            runCatching { SharedProjectGitScope.capture(context, workspacePath) }.getOrNull()
        }
        if (!isTargetCurrent()) return
        WorkspaceGitRepository.inspect(context, workspacePath, runtime())
            .onSuccess {
                snapshot = it
                reviewScope = capturedReviewScope
                diffCache.clear()
            }
            .onFailure {
                snapshot = null
                reviewScope = null
                val (kind, raw) = classifyGitWorkbenchError(it)
                errorKind = kind
                errorRawDetail = raw
                error = it.message ?: context.getString(R.string.agclio_git_workbench_read_failed)
            }
        loading = false
    }

    LaunchedEffect(workspacePath) { reload() }

    DsBottomSheet(onDismiss = onDismiss, animateContentSize = true) {
        review?.let { selected ->
            key(selected) { GitDetachedReviewContent(selected) { review = null } }
            return@DsBottomSheet
        }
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
                        Text(stringResource(R.string.agclio_git_workbench_title), style = AgclioDesign.typography.pageTitle)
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
                    label = stringResource(R.string.agclio_git_workbench_refresh),
                    onClick = { scope.launch { notice = null; reload() } },
                    enabled = !loading && !busy,
                )
            }

            // M15 Sliding Selector
            val changeCount = snapshot?.changes?.size ?: 0
            val wtCount = snapshot?.worktrees?.size ?: 0
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(GitWorkbenchTab.CHANGES, stringResource(R.string.agclio_git_workbench_change_count, changeCount)),
                    DsSegmentOption(GitWorkbenchTab.WORKTREES, stringResource(R.string.agclio_git_workbench_worktree_count, wtCount)),
                ),
                selected = activeTab,
                onSelect = { activeTab = it },
                modifier = Modifier.fillMaxWidth(),
                style = DsSlidingSelectorStyle.Soft,
                size = DsSlidingSelectorSize.Compact,
                textStyle = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium)
            )

            notice?.let { DsHintBanner(text = it, tone = noticeTone) }

            when {
                loading -> DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_status))
                error != null -> {
                    val kind = errorKind ?: GitWorkbenchErrorKind.OTHER
                    val title = when (kind) {
                        GitWorkbenchErrorKind.RUNTIME_MISSING -> stringResource(R.string.workspace_guidance_git_runtime_missing_title)
                        GitWorkbenchErrorKind.GIT_CLI_MISSING -> stringResource(R.string.workspace_guidance_git_cli_missing_title)
                        GitWorkbenchErrorKind.NOT_REPO -> stringResource(R.string.workspace_guidance_git_not_repo_title)
                        GitWorkbenchErrorKind.OTHER -> stringResource(R.string.workspace_guidance_git_read_error_title)
                    }
                    val body = when (kind) {
                        GitWorkbenchErrorKind.RUNTIME_MISSING -> stringResource(R.string.workspace_guidance_git_runtime_missing_body)
                        GitWorkbenchErrorKind.GIT_CLI_MISSING -> stringResource(R.string.workspace_guidance_git_cli_missing_body)
                        GitWorkbenchErrorKind.NOT_REPO -> stringResource(R.string.workspace_guidance_git_not_repo_body)
                        GitWorkbenchErrorKind.OTHER -> stringResource(R.string.workspace_guidance_git_read_error_body)
                    }
                    val icon = when (kind) {
                        GitWorkbenchErrorKind.RUNTIME_MISSING -> DsRoundedIcons.Terminal
                        GitWorkbenchErrorKind.GIT_CLI_MISSING -> DsRoundedIcons.Warning
                        GitWorkbenchErrorKind.NOT_REPO -> DsRoundedIcons.Code
                        GitWorkbenchErrorKind.OTHER -> DsRoundedIcons.Error
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DsEmptyState(
                            icon = icon,
                            title = title,
                            subtitle = body,
                            kind = DsEmptyStateKind.INLINE,
                        )
                        if (kind == GitWorkbenchErrorKind.RUNTIME_MISSING && onInstallRuntime != null) {
                            DsActionPair(
                                secondaryLabel = stringResource(R.string.workspace_guidance_retry),
                                primaryLabel = stringResource(R.string.workspace_guidance_install_linux_runtime),
                                onSecondary = { scope.launch { notice = null; reload() } },
                                onPrimary = onInstallRuntime,
                                secondaryEnabled = !loading && !busy,
                                primaryEnabled = !loading && !busy,
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                DsButton(
                                    text = stringResource(R.string.workspace_guidance_retry),
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = !loading && !busy,
                                    onClick = { scope.launch { notice = null; reload() } },
                                )
                            }
                        }
                        val rawDetail = errorRawDetail?.takeIf { it.isNotBlank() } ?: error.orEmpty()
                        if (kind == GitWorkbenchErrorKind.OTHER && rawDetail.isNotBlank()) {
                            DsDisclosureHeader(
                                title = stringResource(R.string.workspace_guidance_view_diagnostics),
                                expanded = diagnosticsExpanded,
                                onToggle = { diagnosticsExpanded = !diagnosticsExpanded },
                                compact = true,
                            )
                            DsExpandableContent(expanded = diagnosticsExpanded) {
                                DsInsetBlock(
                                    radius = AgclioDesign.radii.sm,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 180.dp),
                                ) {
                                    Text(
                                        text = rawDetail,
                                        fontSize = 11.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp)
                                            .verticalScroll(rememberScrollState()),
                                    )
                                }
                            }
                        }
                    }
                }
                snapshot != null -> {
                    val snap = snapshot!!
                    DsSegmentedContent(
                        selected = activeTab,
                        indexOf = { it.ordinal },
                        modifier = Modifier.fillMaxWidth(),
                        label = "git_workbench_tab",
                    ) { tab ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 460.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (tab == GitWorkbenchTab.CHANGES) {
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
                                                if (!isTargetCurrent()) return@launch
                                                WorkspaceGitRepository.fileDiff(context, snap.repoRoot, change, runtime())
                                                    .onSuccess { diffCache[change.path] = it }
                                                    .onFailure { diffCache[change.path] = it.message ?: context.getString(R.string.agclio_git_workbench_diff_failed) }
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
                                        if (!isTargetCurrent()) return@launch
                                        WorkspaceGitRepository.commit(context, snap.repoRoot, commitMsg, push, runtime())
                                            .onSuccess { msg ->
                                                commitMsg = ""
                                                expandedPath = null
                                                noticeTone = DsStatusTone.SUCCESS
                                                notice = msg
                                                reload()
                                            }
                                            .onFailure { err ->
                                                noticeTone = DsStatusTone.DANGER
                                                notice = err.message ?: context.getString(R.string.agclio_git_workbench_commit_failed)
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
                                    if (isTargetCurrent() && onSelectWorkspace?.invoke(
                                            wt.path, wt.path.substringAfterLast('/').ifBlank { wt.branch },
                                        ) == true) onDismiss()
                                },
                                onRequestRemove = { pendingRemoveWt = it },
                                onReviewWorktree = { wt ->
                                    val pinned = reviewScope ?: return@GitWorktreesTabContent
                                    busy = true
                                    notice = null
                                    scope.launch {
                                        if (!isTargetCurrent()) return@launch
                                        GitDetachedReviewRepository.open(context, pinned, snap.repoRoot, wt.path)
                                            .onSuccess { review = it }
                                            .onFailure { noticeTone = DsStatusTone.WARNING; notice = it.message }
                                        busy = false
                                    }
                                },
                                canReview = reviewScope != null,
                                onCreateReview = { head ->
                                    val pinned = reviewScope ?: return@GitWorktreesTabContent
                                    busy = true
                                    notice = null
                                    scope.launch {
                                        if (!isTargetCurrent()) return@launch
                                        GitDetachedReviewRepository.create(context, pinned, snap.repoRoot, head)
                                            .onSuccess {
                                                reload()
                                                review = it
                                            }
                                            .onFailure { noticeTone = DsStatusTone.WARNING; notice = it.message }
                                        busy = false
                                    }
                                },
                                onCreateWorktree = {
                                    busy = true
                                    notice = null
                                    scope.launch {
                                        if (!isTargetCurrent()) return@launch
                                        WorkspaceGitRepository.createWorktree(context, snap.repoRoot, newBranch, runtime())
                                            .onSuccess { created ->
                                                newBranch = ""
                                                if (!isTargetCurrent()) return@onSuccess
                                                if (onSelectWorkspace?.invoke(
                                                        created.path,
                                                        created.path.substringAfterLast('/').ifBlank { created.branch },
                                                    ) == true) {
                                                    onDismiss()
                                                } else {
                                                    noticeTone = DsStatusTone.SUCCESS
                                                    notice = context.getString(R.string.agclio_git_workbench_created, created.branch)
                                                    reload()
                                                }
                                            }
                                            .onFailure { err ->
                                                noticeTone = DsStatusTone.DANGER
                                                notice = err.message ?: context.getString(R.string.agclio_git_workbench_create_failed)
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
    }

    pendingDiscard?.let { change ->
        val root = snapshot?.repoRoot
        DsConfirmDialog(
            title = stringResource(R.string.agclio_git_workbench_discard_title),
            message = stringResource(R.string.agclio_git_workbench_discard_message, change.path),
            confirmLabel = stringResource(R.string.agclio_git_workbench_discard),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingDiscard = null },
            onConfirm = {
                pendingDiscard = null
                if (root != null) {
                    busy = true
                    scope.launch {
                        if (!isTargetCurrent()) return@launch
                        WorkspaceGitRepository.discardFile(context, root, change, runtime())
                            .onSuccess {
                                if (expandedPath == change.path) expandedPath = null
                                noticeTone = DsStatusTone.SUCCESS
                                notice = context.getString(R.string.agclio_git_workbench_discarded, change.path.substringAfterLast('/'))
                                reload()
                            }
                            .onFailure { err ->
                                noticeTone = DsStatusTone.DANGER
                                notice = err.message ?: context.getString(R.string.agclio_git_workbench_discard_failed)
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
            title = stringResource(R.string.agclio_git_workbench_remove_title),
            message = stringResource(R.string.agclio_git_workbench_remove_message, wt.path, wt.branch),
            confirmLabel = stringResource(R.string.agclio_git_workbench_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingRemoveWt = null },
            onConfirm = {
                pendingRemoveWt = null
                if (root != null) {
                    busy = true
                    scope.launch {
                        if (!isTargetCurrent()) return@launch
                        WorkspaceGitRepository.removeWorktree(context, root, wt.path, runtime())
                            .onSuccess {
                                noticeTone = DsStatusTone.SUCCESS
                                notice = context.getString(R.string.agclio_git_workbench_removed, wt.branch)
                                reload()
                            }
                            .onFailure { err ->
                                noticeTone = DsStatusTone.DANGER
                                notice = err.message ?: context.getString(R.string.agclio_git_workbench_remove_failed)
                            }
                        busy = false
                    }
                }
            },
        )
    }
}

@Composable
internal fun GitChangesTabContent(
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
    readOnly: Boolean = false,
    expandedDiffError: String? = null,
) {
    if (snap.changes.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Check,
            title = stringResource(R.string.agclio_git_workbench_clean),
            kind = DsEmptyStateKind.INLINE,
        )
        return
    }
    val cardFill = dsGroupedCardColor()
    val addedTextColor = dsReadableForeground(cardFill, dsStatusContentColor(DsStatusTone.SUCCESS))
    val deletedTextColor = dsReadableForeground(cardFill, dsStatusContentColor(DsStatusTone.DANGER))
    DsGroupedCard(containerColor = cardFill) {
        snap.changes.forEachIndexed { idx, change ->
            if (idx > 0) DsHairlineDivider()
            val isOpen = expandedPath == change.path
            val badgeColor = when (change.status) {
                "A", "U", "?" -> AppColors.current.success
                "D" -> AppColors.current.danger
                "R" -> AppColors.current.info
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
                            else -> DiffBlock(diffCache[change.path].orEmpty())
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
    DsGroupedCard {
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
    canReview: Boolean,
    onReviewWorktree: (GitWorktreeEntry) -> Unit,
    onCreateReview: (String) -> Unit,
) {
    if (snap.worktrees.isNotEmpty()) {
        val cardFill = dsGroupedCardColor()
        DsGroupedCard(containerColor = cardFill) {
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
                                text = if (wt.isMain) stringResource(R.string.agclio_git_workbench_main_repo) else stringResource(R.string.agclio_git_workbench_isolated),
                                style = AgclioDesign.typography.monoBadge,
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
                                    color = dsReadableForeground(currentTint.compositeOver(cardFill), currentColor),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(currentTint)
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
                    val reviewBase = GitReviewIdentity.base(wt.path).takeIf { wt.branch.startsWith("detached@") }
                    if (reviewBase != null && canReview) {
                        DsButton(
                            text = stringResource(R.string.git_review_open),
                            kind = DsButtonKind.SECONDARY,
                            enabled = !busy,
                            onClick = { onReviewWorktree(wt) },
                        )
                    } else if (!wt.isCurrent && canSwitch) {
                        DsButton(
                            text = stringResource(R.string.agclio_git_workbench_switch),
                            kind = DsButtonKind.SECONDARY,
                            enabled = !busy,
                            onClick = { onSelectWorktree(wt) },
                        )
                    }
                    if (!wt.isMain && reviewBase == null) {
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

    DsGroupedCard {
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
            val preview = WorkspaceGitRepository.siblingWorktreePath(
                snap.repoRoot,
                newBranch.ifBlank { "feat-branch" },
            )
            Text(
                text = stringResource(R.string.agclio_git_workbench_sibling_path, preview),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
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
                Text(stringResource(R.string.git_review_create_hint), style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
