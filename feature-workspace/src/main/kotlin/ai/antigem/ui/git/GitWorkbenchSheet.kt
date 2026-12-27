package ai.antigem.ui.git

import ai.antigem.core.resources.R
import ai.antigem.data.git.GitDetachedReviewRepository
import ai.antigem.data.git.GitFileChange
import ai.antigem.data.git.GitInspectException
import ai.antigem.data.git.GitRepoSnapshot
import ai.antigem.data.git.GitWorktreeEntry
import ai.antigem.data.git.WorkspaceGitRepository
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedProjectGitScope
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.checkpoint.FullDiffContent
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    worktreesOnly:Boolean=false,
    onOpenComparisonSession: ((ai.antigem.data.session.SessionKey, String, String?) -> Boolean)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeTab by remember(openWorktreesInitially,worktreesOnly) {
        mutableStateOf(if (openWorktreesInitially||worktreesOnly) GitWorkbenchTab.WORKTREES else GitWorkbenchTab.CHANGES)
    }
    fun runtime() = boundRuntime ?: RuntimeEnvironments.current(context)
    val comparisonRuntime = runtime()
    val owner = WorkspaceGitRepository.projectionOwner(context, workspacePath, comparisonRuntime)
    val projection = key(owner) {
        val current by remember(owner) { WorkspaceGitRepository.projection.observe(owner) }
            .collectAsStateWithLifecycle(initialValue = WorkspaceGitRepository.projection.states.value[owner])
        current
    }
    val snapshot = projection?.snapshot
    val loading = projection?.refreshing ?: true
    val failure = projection?.error
    val error = failure?.message ?: failure?.let { context.getString(R.string.agclio_git_workbench_read_failed) }
    val errorDetails = failure?.let(::classifyGitWorkbenchError)
    val errorKind = errorDetails?.first
    val errorRawDetail = errorDetails?.second
    val currentOwner by rememberUpdatedState(owner)
    fun targetCurrent() = isTargetCurrent() && currentOwner == owner &&
        WorkspaceGitRepository.projectionOwner(context, workspacePath, comparisonRuntime) == owner
    var busy by remember(owner) { mutableStateOf(false) }
    var diagnosticsExpanded by remember(owner) { mutableStateOf(false) }
    var notice by remember(owner) { mutableStateOf<String?>(null) }
    var noticeTone by remember(owner) { mutableStateOf(DsStatusTone.SUCCESS) }

    var expandedPath by remember(owner) { mutableStateOf<String?>(null) }
    val diffCache = remember(owner) { mutableStateMapOf<String, String>() }
    val diffErrors = remember(owner) { mutableStateMapOf<String, String>() }
    var loadingDiffPath by remember(owner) { mutableStateOf<String?>(null) }
    var pendingDiscard by remember(owner) { mutableStateOf<Pair<GitRepoSnapshot,GitFileChange>?>(null) }
    var pendingRemoveWt by remember(owner) { mutableStateOf<GitWorktreeEntry?>(null) }
    var reviewScope by remember(owner) { mutableStateOf<SharedProjectGitScope?>(null) }
    var review by remember(owner) { mutableStateOf<GitDetachedReviewRepository.Review?>(null) }
    val reviewScroll = remember(review) { ScrollState(0) }

    var commitMsg by remember(owner) { mutableStateOf("") }
    var newBranch by remember(owner) { mutableStateOf("") }

    val comparisonDraft = remember(
        owner, snapshot?.repositoryId, snapshot?.ownerScope, snapshot?.ownerBinding,
    ) { ComparisonDraft() }

    var fullDiff by remember(
        owner, snapshot?.repositoryId, snapshot?.ownerScope, snapshot?.ownerBinding,
    ) { mutableStateOf<Pair<String, String>?>(null) }
    val openFileDiff: (String, String) -> Unit = { path, diff ->
        if (targetCurrent()) fullDiff = path to diff
    }

    suspend fun reload(force: Boolean = false) {
        if (!targetCurrent()) return
        diagnosticsExpanded = false
        val result = WorkspaceGitRepository.refreshProjection(context, workspacePath, comparisonRuntime, force, owner)
        if (!targetCurrent()) return
        result.onSuccess { snap ->
            // Retain the expanded file and its rendered diff while the real replacement is read.
            val path = expandedPath
            diffCache.keys.toList().filter { it != path }.forEach { diffCache.remove(it) }
            diffErrors.clear()
            val change = snap.changes.firstOrNull { it.path == path }
            if (path != null && change == null) {
                expandedPath = null
                diffCache.remove(path)
            } else if (path != null && change != null) {
                if (path !in diffCache) loadingDiffPath = path
                WorkspaceGitRepository.fileDiff(context, snap.repoRoot, change, comparisonRuntime, snap.repositoryId, snap.ownerScope, snap.ownerBinding)
                    .onSuccess { if (targetCurrent()) diffCache[path] = it }
                    .onFailure { if (targetCurrent()) diffErrors[path] = it.message ?: context.getString(R.string.agclio_git_workbench_diff_failed) }
                if (loadingDiffPath == path) loadingDiffPath = null
            }
        }
    }

    LaunchedEffect(owner) {
        if (snapshot == null || loading) reload()
    }
    LaunchedEffect(owner, snapshot?.repositoryId) {
        if (snapshot == null || worktreesOnly) return@LaunchedEffect
        val captured = withContext(Dispatchers.IO) {
            runCatching { SharedProjectGitScope.capture(context, workspacePath) }.getOrNull()
        }
        if (targetCurrent()) reviewScope = captured
    }

    DsBottomSheet(onDismiss = onDismiss, animateContentSize = true) {
        BackHandler(enabled = diagnosticsExpanded || (review != null && activeTab == GitWorkbenchTab.WORKTREES)) {
            if (diagnosticsExpanded) diagnosticsExpanded = false else review = null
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
                        Text(stringResource(R.string.agclio_git_workbench_title), style = AgclioDesign.typography.pageTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        snapshot?.let { snap ->
                            val syncTag = buildString {
                                append(snap.branch)
                                if (snap.ahead > 0) append(" · ↑${snap.ahead}")
                                if (snap.behind > 0) append(" · ↓${snap.behind}")
                            }
                            Text(
                                text = syncTag,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = AgclioDesign.typography.monoBadge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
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
            if(!worktreesOnly)DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(GitWorkbenchTab.CHANGES, if (snapshot == null || !snapshot.statusKnown) stringResource(R.string.agclio_git_workbench_changes_label) else stringResource(R.string.agclio_git_workbench_change_count, snapshot.changes.size)),
                    DsSegmentOption(GitWorkbenchTab.WORKTREES, if (snapshot == null) stringResource(R.string.agclio_git_workbench_worktrees_label) else stringResource(R.string.agclio_git_workbench_worktree_count, snapshot.worktrees.size)),
                ),
                selected = activeTab,
                onSelect = { activeTab = it },
                modifier = Modifier.fillMaxWidth(),
                style = DsSlidingSelectorStyle.Soft,
                size = DsSlidingSelectorSize.Compact,
                textStyle = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium)
            )

            notice?.let { DsHintBanner(text = it, tone = noticeTone) }
            if (snapshot != null && error != null) DsHintBanner(text = error, tone = DsStatusTone.WARNING)
            snapshot?.let { snap ->
                val ciCwd = if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) snap.repoRoot
                    else RuntimeEnvironments.projectPathForRuntime(context, comparisonRuntime, snap.repoRoot)
                GitHubCiRepairSection(ciCwd, ::targetCurrent)
            }


            when {
                loading && snapshot == null -> DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_status))
                error != null && snapshot == null -> {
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
                    val rawDetail = errorRawDetail?.takeIf(String::isNotBlank) ?: error.orEmpty()
                    val hasDiagnostics = kind == GitWorkbenchErrorKind.OTHER && rawDetail.isNotBlank()
                    DsMorphingContent(
                        targetState = diagnosticsExpanded && hasDiagnostics,
                        modifier = Modifier.fillMaxWidth(),
                        direction = { _, showing -> if (showing) 1 else -1 },
                        label = "git_workbench_diagnostics",
                    ) { showDiagnostics ->
                        if (showDiagnostics) {
                            Column(Modifier.fillMaxWidth()) {
                                DsSheetHeader(
                                    title = stringResource(R.string.workspace_guidance_view_diagnostics),
                                    leading = {
                                        DsIconButton(
                                            icon = DsRoundedIcons.Back,
                                            label = stringResource(R.string.agent_approval_panel_back),
                                            onClick = { diagnosticsExpanded = false },
                                        )
                                    },
                                )
                                DsSheetScrollColumn(Modifier.dsSheetHeightCap(0.62f)) {
                                    Text(
                                        text = rawDetail,
                                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        } else {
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
                                if (hasDiagnostics) {
                                    DsSettingsRow(
                                        title = stringResource(R.string.workspace_guidance_view_diagnostics),
                                        showChevron = true,
                                        onClick = { diagnosticsExpanded = true },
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
                        val tabScroll = key(owner, tab) { rememberScrollState() }
                        val scroll = if (review != null && tab == GitWorkbenchTab.WORKTREES) reviewScroll else tabScroll
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 460.dp)
                                .verticalScroll(scroll),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (tab == GitWorkbenchTab.CHANGES) {
                                GitChangesTabContent(
                                    snap = snap,
                                    expandedPath = expandedPath,
                                    diffCache = diffCache,
                                    loadingDiffPath = loadingDiffPath,
                                    expandedDiffError = expandedPath?.let { diffErrors[it] },
                                    onOpenDiff = openFileDiff,
                                    commitMsg = commitMsg,
                                    busy = busy,
                                    onToggleFile = { change ->
                                        if (expandedPath == change.path) {
                                            expandedPath = null
                                        } else {
                                            expandedPath = change.path
                                            if (change.path !in diffCache) {
                                                loadingDiffPath = change.path
                                                diffErrors.remove(change.path)
                                                scope.launch {
                                                    if (!targetCurrent()) return@launch
                                                    WorkspaceGitRepository.fileDiff(context, snap.repoRoot, change, comparisonRuntime, snap.repositoryId, snap.ownerScope, snap.ownerBinding)
                                                        .onSuccess { diffCache[change.path] = it }
                                                        .onFailure { diffErrors[change.path] = it.message ?: context.getString(R.string.agclio_git_workbench_diff_failed) }
                                                    if (loadingDiffPath == change.path) loadingDiffPath = null
                                                }
                                            }
                                        }
                                    },
                                    onRequestDiscard = { pendingDiscard = snap to it },
                                    onCommitMsgChange = { commitMsg = it },
                                    onCommit = { push ->
                                        busy = true
                                        notice = null
                                        scope.launch {
                                            if (!targetCurrent()) return@launch
                                            WorkspaceGitRepository.commit(context, snap.repoRoot, commitMsg, push, comparisonRuntime, snap)
                                                .onSuccess { msg ->
                                                    commitMsg = ""
                                                    expandedPath = null
                                                    noticeTone = DsStatusTone.SUCCESS
                                                    notice = msg
                                                    reload(force = true)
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
                                DsMorphingContent(
                                    targetState = review,
                                    modifier = Modifier.fillMaxWidth(),
                                    direction = { _, selected -> if (selected != null) 1 else -1 },
                                    label = "git_worktree_review",
                                ) { selected ->
                                    if (selected != null) {
                                        key(selected) {
                                            GitDetachedReviewContent(selected, openFileDiff) { review = null }
                                        }
                                    } else {
                                        GitWorktreesTabContent(
                                            snap = snap,
                                            newBranch = newBranch,
                                            busy = busy,
                                            canSwitch = onSelectWorkspace != null,
                                            onNewBranchChange = { newBranch = it },
                                            onSelectWorktree = { wt ->
                                                busy=true;notice=null
                                                scope.launch { try{
                                                    if (!targetCurrent()) return@launch
                                                    WorkspaceGitRepository.selectWorktree(context,snap.repoRoot,wt.path,comparisonRuntime,snap.repositoryId).onSuccess { selected->
                                                        if(targetCurrent()&&onSelectWorkspace?.invoke(selected.path,selected.path.substringAfterLast('/').ifBlank{selected.branch})==true)onDismiss()
                                                    }.onFailure{ noticeTone=DsStatusTone.DANGER;notice=it.message }
                                                }finally{busy=false} }
                                            },
                                            onRequestRemove = { pendingRemoveWt = it },
                                            onReviewWorktree = { wt ->
                                                val pinned = reviewScope ?: return@GitWorktreesTabContent
                                                busy = true
                                                notice = null
                                                scope.launch {
                                                    if (!targetCurrent()) return@launch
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
                                                    if (!targetCurrent()) return@launch
                                                    GitDetachedReviewRepository.create(context, pinned, snap.repoRoot, head)
                                                        .onSuccess {
                                                            reload(force = true)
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
                                                    if (!targetCurrent()) return@launch
                                                    WorkspaceGitRepository.createWorktree(context, snap.repoRoot, newBranch, comparisonRuntime,snap.repositoryId)
                                                        .onSuccess { created ->
                                                            newBranch = ""
                                                            if (!targetCurrent()) return@onSuccess
                                                            if (onSelectWorkspace?.invoke(
                                                                    created.path,
                                                                    created.path.substringAfterLast('/').ifBlank { created.branch },
                                                                ) == true) {
                                                                onDismiss()
                                                            } else {
                                                                noticeTone = DsStatusTone.SUCCESS
                                                                notice = context.getString(R.string.agclio_git_workbench_created, created.branch)
                                                                reload(force = true)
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
                                GitComparisonContent(snap, comparisonRuntime, ::targetCurrent, onOpenComparisonSession, comparisonDraft)
                            }
                        }
                    }
                }
            }
        }
    }

    fullDiff?.let { (path, diff) ->
        GitFullDiffDialog(path = path, diff = diff, onDismiss = { fullDiff = null })
    }

    pendingDiscard?.let { (selected,change) ->
        val root = selected.repoRoot
        DsConfirmDialog(
            title = stringResource(R.string.agclio_git_workbench_discard_title),
            message = stringResource(R.string.agclio_git_workbench_discard_message, change.path),
            confirmLabel = stringResource(R.string.agclio_git_workbench_discard),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingDiscard = null },
            onConfirm = {
                pendingDiscard = null
                if (root.isNotBlank()) {
                    busy = true
                    scope.launch {
                        if (!targetCurrent()) return@launch
                        WorkspaceGitRepository.discardFile(context, root, change, comparisonRuntime, selected)
                            .onSuccess {
                                if (expandedPath == change.path) expandedPath = null
                                noticeTone = DsStatusTone.SUCCESS
                                notice = context.getString(R.string.agclio_git_workbench_discarded, change.path.substringAfterLast('/'))
                                reload(force = true)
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
                        if (!targetCurrent()) return@launch
                        WorkspaceGitRepository.removeWorktree(context, root, wt.path, comparisonRuntime,wt.repositoryId,wt.head)
                            .onSuccess {
                                noticeTone = DsStatusTone.SUCCESS
                                notice = context.getString(R.string.agclio_git_workbench_removed, wt.branch)
                                reload(force = true)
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
private fun GitFullDiffDialog(path: String, diff: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            overlayHeader = true,
            containerColor = dsGroupedCanvasColor(),
            header = {
                DsTopBar(
                    title = path,
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.agent_approval_panel_back),
                    onNavigateBack = onDismiss,
                ) {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Copy,
                        contentDescription = stringResource(R.string.file_link_handler_copy_content),
                        onClick = { clipboard.setText(AnnotatedString(diff)) },
                    )
                }
            },
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            SelectionContainer {
                FullDiffContent(
                    diff = diff,
                    modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                    contentPadding = PaddingValues(
                        top = headerHeight + AgclioDesign.spacing.sm,
                        bottom = AgclioDesign.spacing.xl,
                    ),
                )
            }
        }
    }
}
