package ai.antigem.ui.ide

import androidx.compose.foundation.border
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsActivityIndicator

import ai.antigem.ui.components.ChatToastType

import ai.antigem.ui.components.AppToastHelper

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.daemon.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitSourceControlView(
    activeProject: ProjectItem?,
    onOpenFileDiff: (filePath: String, isStaged: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    isVisible: Boolean = true
) {
    // Reset pending confirmations, commit details and async work on a project
    // change instead of applying an old repository's paths to the new one.
    key(activeProject?.path, ai.antigem.data.local.RustPublicServices.gitConnectionScope()) {
        GitSourceControlContent(activeProject, onOpenFileDiff, modifier, isVisible)
    }
}

@Composable
private fun GitSourceControlContent(
    activeProject: ProjectItem?,
    onOpenFileDiff: (filePath: String, isStaged: Boolean) -> Unit,
    modifier: Modifier,
    isVisible: Boolean
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var status by remember { mutableStateOf<GitStatusResponse?>(null) }
    var branches by remember { mutableStateOf<List<GitBranchInfo>>(emptyList()) }
    var commitLogs by remember { mutableStateOf<List<GitCommitLog>>(emptyList()) }
    var commitDetailsCache by remember { mutableStateOf<Map<String, GitCommitDetails>>(emptyMap()) }
    var expandedCommitHash by remember { mutableStateOf<String?>(null) }
    var loadingCommitHash by remember { mutableStateOf<String?>(null) }

    var isLoading by remember { mutableStateOf(false) }
    var isOperating by remember { mutableStateOf(false) }

    var commitMessage by remember { mutableStateOf("") }
    var stagedExpanded by remember { mutableStateOf(true) }
    var changesExpanded by remember { mutableStateOf(true) }
    var untrackedExpanded by remember { mutableStateOf(true) }
    var historyExpanded by remember { mutableStateOf(true) }

    var showBranchMenu by remember { mutableStateOf(false) }
    var showNewBranchDialog by remember { mutableStateOf(false) }
    var newBranchName by remember { mutableStateOf("") }
    var showStashMenu by remember { mutableStateOf(false) }
    var showStashDialog by remember { mutableStateOf(false) }
    var stashMessage by remember { mutableStateOf("") }

    var pendingDiscardFile by remember { mutableStateOf<String?>(null) }
    var showDiscardAllDialog by remember { mutableStateOf(false) }
    var showDiscardAllUntrackedDialog by remember { mutableStateOf(false) }
    var showUnstageAllDialog by remember { mutableStateOf(false) }
    var showPullDialog by remember { mutableStateOf(false) }
    var showPushDialog by remember { mutableStateOf(false) }
    var showCommitDialog by remember { mutableStateOf(false) }



    // Git Config Dialog State
    var showConfigDialog by remember { mutableStateOf(false) }
    var configPromptReason by remember { mutableStateOf<String?>(null) }
    var configUserName by remember { mutableStateOf("") }
    var configUserEmail by remember { mutableStateOf("") }
    var configPullRebase by remember { mutableStateOf("") }
    var configRemoteUrl by remember { mutableStateOf("") }
    var configIsGlobal by remember { mutableStateOf(false) }
    var isLoadingConfig by remember { mutableStateOf(false) }

    // Error / Detailed Output Modal State
    var executionError by remember { mutableStateOf<Pair<String, String>?>(null) }
    var lastStatusError by remember { mutableStateOf<String?>(null) }
    var remoteJob by remember { mutableStateOf<Job?>(null) }
    var remoteLog by remember { mutableStateOf("") }
    var remoteTitle by remember { mutableStateOf("") }

    var refreshJob by remember { mutableStateOf<Job?>(null) }
    fun refreshGitData() {
        val projPath = activeProject?.path ?: return
        refreshJob?.cancel()
        refreshJob = scope.launch {
            isLoading = true
            try {
            val s = GitApiClient.getStatus(projPath)
            status = s
            if (!s?.error.isNullOrBlank()) {
                val error = s?.error ?: "Git status read failed"
                if (lastStatusError != error && executionError == null) {
                    executionError = Pair("Git status read failed", error)
                }
                lastStatusError = error
                branches = emptyList()
                commitLogs = emptyList()
            } else if (s != null && s.isGitRepo) {
                lastStatusError = null
                branches = GitApiClient.getBranches(projPath)
                commitLogs = GitApiClient.getLog(projPath, 20)
            } else {
                lastStatusError = null
                branches = emptyList()
                commitLogs = emptyList()
            }
            } finally {
                if (refreshJob === currentCoroutineContext()[Job]) isLoading = false
            }
        }
    }

    fun runRemote(project: String, push: Boolean) {
        if (isOperating) return
        val live = GitApiClient.supportsLiveRemote()
        isOperating = true
        scope.launch {
            val job = currentCoroutineContext()[Job]
            if (live) {
                remoteTitle = if (push) context.getString(R.string.git_source_control_view_git_push) else context.getString(R.string.git_source_control_view_git_pull)
                remoteLog = ""
                remoteJob = job
            }
            val output: ((String) -> Unit)? = if (live) { line ->
                scope.launch {
                    if (remoteJob === job && job?.isActive == true) {
                        remoteLog = (remoteLog + line + "\n").takeLast(24_000)
                    }
                }
            } else null
            try {
                val result = if (push) GitApiClient.pushDetailed(project, output) else GitApiClient.pullDetailed(project, output)
                if (result.success) {
                    AppToastHelper.showToast(context.getString(if (push) R.string.git_sc_push_success else R.string.git_sc_pull_success), ChatToastType.SUCCESS)
                } else {
                    executionError = Pair(if (push) "推送失败" else "拉取失败", result.error.ifBlank { result.output }.ifBlank { "Git 操作失败。" })
                }
            } catch (cancelled: CancellationException) {
                if (live && remoteJob === job) {
                    executionError = Pair("Git 操作已请求取消", "远程操作可能已经生效，请刷新仓库确认。")
                }
                throw cancelled
            } finally {
                remoteJob = null
                remoteLog = ""
                isOperating = false
                refreshGitData()
            }
        }
    }

    // Initial load & Project switch
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(activeProject?.path, isVisible, lifecycleOwner) {
        if (!isVisible || activeProject == null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            refreshGitData()
            try {
                while (true) {
                    delay(3000)
                    if (refreshJob?.isActive == true || isOperating) continue
                    val projPath = activeProject.path
                    val freshStatus = GitApiClient.getStatus(projPath)
                    if (refreshJob?.isActive != true && !isOperating && freshStatus != null && freshStatus != status) {
                        status = freshStatus
                        if (!freshStatus.error.isNullOrBlank()) {
                            branches = emptyList()
                            commitLogs = emptyList()
                        } else if (freshStatus.isGitRepo) {
                            val freshBranches = GitApiClient.getBranches(projPath)
                            val freshLogs = GitApiClient.getLog(projPath, 20)
                            if (refreshJob?.isActive != true && !isOperating) {
                                branches = freshBranches
                                commitLogs = freshLogs
                            }
                        } else {
                            branches = emptyList()
                            commitLogs = emptyList()
                        }
                    }
                }
            } finally {
                refreshJob?.cancel()
                isLoading = false
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        // --- 1. Branch & Sync Header ---
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                .background(dsSoftSelectedFill())
                .border(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(AgclioDesign.radii.md))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (status?.isGitRepo != false) {
                    Box {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                .background(dsGroupedCardColor())
                                .border(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f), RoundedCornerShape(AgclioDesign.radii.sm))
                                .clickable { showBranchMenu = true }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Branch,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = status?.branch ?: "HEAD",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(
                                    imageVector = DsRoundedIcons.Down,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }

                        DsAnchoredPopup(
                            expanded = showBranchMenu,
                            onDismissRequest = { showBranchMenu = false }
                        ) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.git_source_control_view_create_new_branch), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary) },
                                onClick = {
                                    showBranchMenu = false
                                    newBranchName = ""
                                    showNewBranchDialog = true
                                }
                            )
                            DsHairlineDivider()
                            branches.forEach { b ->
                                DsActionItem(
                                    text = {
                                        Text(
                                            text = b.name,
                                            fontWeight = if (b.isCurrent) FontWeight.Bold else FontWeight.Normal,
                                            color = if (b.isCurrent) AppColors.primary else MaterialTheme.colorScheme.onSurface
                                        )
                                    },
                                    selected = b.isCurrent,
                                    onClick = {
                                        showBranchMenu = false
                                        val projPath = activeProject?.path ?: return@DsActionItem
                                        scope.launch {
                                            isOperating = true
                                            val ok = GitApiClient.checkoutBranch(projPath, b.name, create = false)
                                            if (ok) {
                                                refreshGitData()
                                                AppToastHelper.showToast(context.getString(R.string.git_sc_switched_branch, b.name), ChatToastType.SUCCESS)
                                            } else {
                                                AppToastHelper.showToast(context.getString(R.string.git_sc_failed_switch_branch), ChatToastType.ERROR)
                                            }
                                            isOperating = false
                                        }
                                    }
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = stringResource(R.string.git_source_control_view_git_control),
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                if (status?.isGitRepo != false) {
                    // Pull Button
                    DsIconButton(
                        icon = DsRoundedIcons.Download,
                        label = stringResource(R.string.git_source_control_view_pull),
                        onClick = { showPullDialog = true },
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                        iconSize = DsRoundedIcons.fileTreeSize
                    )

                    // Push Button with Unpushed Commit Count Badge
                    val unpushedCount = status?.unpushedCount ?: status?.ahead ?: 0
                    Box {
                        DsIconButton(
                            icon = DsRoundedIcons.Upload,
                            label = stringResource(R.string.git_source_control_view_push),
                            onClick = { showPushDialog = true },
                            modifier = Modifier.size(32.dp),
                            tint = if (unpushedCount > 0) AppColors.primary else MaterialTheme.colorScheme.onSurface,
                            iconSize = DsRoundedIcons.fileTreeSize
                        )
                        if (unpushedCount > 0) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 2.dp, y = (-2).dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AppColors.primary)
                            ) {
                                Text(
                                    text = if (unpushedCount > 99) "99+" else "$unpushedCount",
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    fontSize = 8.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 3.5.dp, vertical = 0.5.dp)
                                )
                            }
                        }
                    }

                    // Stash Menu
                    Box {
                        DsIconButton(
                            icon = DsRoundedIcons.Archive,
                            label = stringResource(R.string.git_source_control_view_stash),
                            onClick = { showStashMenu = true },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface,
                            iconSize = DsRoundedIcons.fileTreeSize
                        )

                        DsAnchoredPopup(
                            expanded = showStashMenu,
                            onDismissRequest = { showStashMenu = false }
                        ) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.git_source_control_view_stash_changes)) },
                                onClick = {
                                    showStashMenu = false
                                    stashMessage = ""
                                    showStashDialog = true
                                }
                            )
                            if (status?.hasStash == true) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.git_source_control_view_pop_stash_apply_drop)) },
                                    onClick = {
                                        showStashMenu = false
                                        val projPath = activeProject?.path ?: return@DsActionItem
                                        scope.launch {
                                            isOperating = true
                                            val ok = GitApiClient.stashPop(projPath)
                                            refreshGitData()
                                            AppToastHelper.showToast(context.getString(if (ok) R.string.git_sc_stash_applied else R.string.git_sc_stash_pop_failed), if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)
                                            isOperating = false
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                // Config / Settings Button
                DsIconButton(
                    icon = DsRoundedIcons.Settings,
                    label = stringResource(R.string.git_source_control_view_git_config),
                    onClick = {
                        val projPath = activeProject?.path ?: return@DsIconButton
                        scope.launch {
                            isLoadingConfig = true
                            val cfg = GitApiClient.getConfig(projPath)
                            if (cfg != null) {
                                configUserName = cfg.userName
                                configUserEmail = cfg.userEmail
                                configPullRebase = cfg.pullRebase
                                configRemoteUrl = cfg.remoteUrl
                            }
                            isLoadingConfig = false
                            showConfigDialog = true
                        }
                    },
                    modifier = Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                    iconSize = DsRoundedIcons.fileTreeSize
                )

            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // --- NON-GIT REPOSITORY VIEW ---
        if (status != null && !status!!.isGitRepo) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                DsEmptyState(
                    icon = DsRoundedIcons.FolderOff,
                    title = stringResource(R.string.git_source_control_view_not_a_git_repository),
                    subtitle = stringResource(R.string.git_source_control_view_initialize_this_workspace_to_track_changes_create),
                    actionLabel = stringResource(R.string.git_source_control_view_initialize_git_repository),
                    onAction = {
                        if (isOperating) return@DsEmptyState
                        val projPath = activeProject?.path ?: return@DsEmptyState
                        scope.launch {
                            isOperating = true
                            val res = GitApiClient.initRepo(projPath)
                            if (res.success) {
                                AppToastHelper.showToast(context.getString(R.string.git_sc_repo_initialized), ChatToastType.SUCCESS)
                                refreshGitData()
                            } else {
                                executionError = Pair("初始化失败", res.error.ifBlank { "无法初始化 Git 仓库。" })
                            }
                            isOperating = false
                        }
                    }
                )
            }
        } else {
            // --- 2. Commit Message Box ---
            DsTextField(
                value = commitMessage,
                onValueChange = { commitMessage = it },
                placeholder = stringResource(R.string.git_source_control_view_commit_message),
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                minLines = 2,
                maxLines = 4
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Commit Button
            DsButton(
                text = stringResource(R.string.git_source_control_view_commit),
                onClick = {
                    if (commitMessage.isBlank()) {
                        AppToastHelper.showToast(context.getString(R.string.git_sc_enter_commit_message))
                        return@DsButton
                    }
                    val projPath = activeProject?.path ?: return@DsButton
                    scope.launch {
                        isOperating = true
                        val cfg = GitApiClient.getConfig(projPath)
                        isOperating = false
                        if (cfg == null || cfg.userName.isBlank() || cfg.userEmail.isBlank()) {
                            if (cfg != null) {
                                configUserName = cfg.userName
                                configUserEmail = cfg.userEmail
                                configPullRebase = cfg.pullRebase
                                configRemoteUrl = cfg.remoteUrl
                            }
                            configPromptReason = "在 Git 中提交需要作者姓名和邮箱。请在下面填写后再继续："
                            showConfigDialog = true
                        } else {
                            showCommitDialog = true
                        }
                    }
                },
                enabled = !isOperating && (status?.hasChanges == true || commitMessage.isNotBlank()),
                loading = isOperating,
                leadingIcon = DsRoundedIcons.Check,
                minHeight = 38.dp,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            // --- 3. Changes / Staged Lists & History (Scrollable) ---
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                // STAGED CHANGES SECTION
                val staged = status?.stagedFiles ?: emptyList()
                if (staged.isNotEmpty()) {
                    item {
                        SectionHeader(
                            title = stringResource(R.string.workspace_git_staged_changes),
                            count = staged.size,
                            isExpanded = stagedExpanded,
                            onToggle = { stagedExpanded = !stagedExpanded },
                            actions = {
                                DsIconButton(
                                    icon = DsRoundedIcons.Remove,
                                    label = stringResource(R.string.git_source_control_view_unstage_all),
                                    onClick = { showUnstageAllDialog = true },
                                    modifier = Modifier.size(32.dp),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    iconSize = DsRoundedIcons.fileTreeSize
                                )
                            }
                        )
                    }

                    if (stagedExpanded) {
                        items(staged) { file ->
                            GitFileRow(
                                file = file,
                                onClick = { onOpenFileDiff(file.path, true) },
                                onAction = {
                                    val projPath = activeProject?.path ?: return@GitFileRow
                                    scope.launch {
                                        GitApiClient.unstage(projPath, listOf(file.path))
                                        refreshGitData()
                                    }
                                },
                                actionIcon = DsRoundedIcons.Remove,
                                actionDesc = "Unstage"
                            )
                        }
                    }
                }

                // UNSTAGED CHANGES SECTION
                val unstaged = status?.unstagedFiles ?: emptyList()
                if (unstaged.isNotEmpty()) {
                    item {
                        SectionHeader(
                            title = stringResource(R.string.workspace_git_changes),
                            count = unstaged.size,
                            isExpanded = changesExpanded,
                            onToggle = { changesExpanded = !changesExpanded },
                            actions = {
                                Row {
                                    DsIconButton(
                                        icon = DsRoundedIcons.Undo,
                                        label = stringResource(R.string.git_source_control_view_discard_all),
                                        onClick = { showDiscardAllDialog = true },
                                        modifier = Modifier.size(32.dp),
                                        tint = ai.antigem.theme.AppColors.danger,
                                        iconSize = DsRoundedIcons.fileTreeSize
                                    )
                                    DsIconButton(
                                        icon = DsRoundedIcons.Add,
                                        label = stringResource(R.string.git_source_control_view_stage_all),
                                        onClick = {
                                            val projPath = activeProject?.path ?: return@DsIconButton
                                            scope.launch {
                                                GitApiClient.stage(projPath, emptyList())
                                                refreshGitData()
                                            }
                                        },
                                        modifier = Modifier.size(32.dp),
                                        tint = ai.antigem.theme.AppColors.success,
                                        iconSize = DsRoundedIcons.fileTreeSize
                                    )
                                }
                            }
                        )
                    }

                    if (changesExpanded) {
                        items(unstaged) { file ->
                            GitFileRow(
                                file = file,
                                onClick = { onOpenFileDiff(file.path, false) },
                                onAction = {
                                    val projPath = activeProject?.path ?: return@GitFileRow
                                    scope.launch {
                                        GitApiClient.stage(projPath, listOf(file.path))
                                        refreshGitData()
                                    }
                                },
                                actionIcon = DsRoundedIcons.Add,
                                actionDesc = "Stage",
                                onDiscard = {
                                    pendingDiscardFile = file.path
                                }
                            )
                        }
                    }
                }

                // UNTRACKED FILES SECTION
                val untracked = status?.untrackedFiles ?: emptyList()
                if (untracked.isNotEmpty()) {
                    item {
                        SectionHeader(
                            title = stringResource(R.string.workspace_git_untracked),
                            count = untracked.size,
                            isExpanded = untrackedExpanded,
                            onToggle = { untrackedExpanded = !untrackedExpanded },
                            actions = {
                                Row {
                                    DsIconButton(
                                        icon = DsRoundedIcons.Undo,
                                        label = stringResource(R.string.git_source_control_view_discard_all_untracked),
                                        onClick = { showDiscardAllUntrackedDialog = true },
                                        modifier = Modifier.size(32.dp),
                                        tint = ai.antigem.theme.AppColors.danger,
                                        iconSize = DsRoundedIcons.fileTreeSize
                                    )
                                    DsIconButton(
                                        icon = DsRoundedIcons.Add,
                                        label = stringResource(R.string.git_source_control_view_stage_all_untracked),
                                        onClick = {
                                            val projPath = activeProject?.path ?: return@DsIconButton
                                            scope.launch {
                                                GitApiClient.stage(projPath, untracked.map { it.path })
                                                refreshGitData()
                                            }
                                        },
                                        modifier = Modifier.size(32.dp),
                                        tint = ai.antigem.theme.AppColors.success,
                                        iconSize = DsRoundedIcons.fileTreeSize
                                    )
                                }
                            }
                        )
                    }

                    if (untrackedExpanded) {
                        items(untracked) { file ->
                            GitFileRow(
                                file = file,
                                onClick = { onOpenFileDiff(file.path, false) },
                                onAction = {
                                    val projPath = activeProject?.path ?: return@GitFileRow
                                    scope.launch {
                                        GitApiClient.stage(projPath, listOf(file.path))
                                        refreshGitData()
                                    }
                                },
                                actionIcon = DsRoundedIcons.Add,
                                actionDesc = "Stage",
                                onDiscard = {
                                    pendingDiscardFile = file.path
                                }
                            )
                        }
                    }
                }

                // Empty state if no changes
                if (status != null && status?.hasChanges == false) {
                    item {
                        DsEmptyState(
                            icon = DsRoundedIcons.Success,
                            title = stringResource(R.string.git_source_control_view_working_tree_is_clean)
                        )
                    }
                }

                // COMMIT HISTORY SECTION
                item {
                    Spacer(modifier = Modifier.height(12.dp))
                    SectionHeader(
                        title = stringResource(R.string.workspace_git_commit_history),
                        count = commitLogs.size,
                        isExpanded = historyExpanded,
                        onToggle = {
                            historyExpanded = !historyExpanded
                            if (historyExpanded && commitLogs.isEmpty()) {
                                val projPath = activeProject?.path ?: return@SectionHeader
                                scope.launch { commitLogs = GitApiClient.getLog(projPath, 20) }
                            }
                        }
                    )
                }

                if (historyExpanded) {
                    items(commitLogs) { commit ->
                        val isExpanded = expandedCommitHash == commit.hash
                        val details = commitDetailsCache[commit.hash]
                        val isLoadingDetails = loadingCommitHash == commit.hash

                        CommitLogRow(
                            commit = commit,
                            isExpanded = isExpanded,
                            details = details,
                            isLoadingDetails = isLoadingDetails,
                            onToggle = {
                                if (isExpanded) {
                                    expandedCommitHash = null
                                } else {
                                    expandedCommitHash = commit.hash
                                    if (details == null && activeProject != null) {
                                        loadingCommitHash = commit.hash
                                        scope.launch {
                                            val d = GitApiClient.getCommitDetails(activeProject.path, commit.hash)
                                            if (d != null) {
                                                commitDetailsCache = commitDetailsCache + (commit.hash to d)
                                            }
                                            loadingCommitHash = null
                                        }
                                    }
                                }
                            },
                            onOpenFileDiff = { filePath ->
                                val projPath = activeProject?.path ?: return@CommitLogRow
                                scope.launch {
                                    val diffText = GitApiClient.getCommitFileDiff(projPath, commit.hash, filePath) ?: ""
                                    IdeDaemonManager.openDiffTab(filePath, diffText, false, commit.hash)
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    // --- DIALOGS ---

    // 1. Git Config Dialog
    if (showConfigDialog) {
        var pullRebaseMenuOpen by remember { mutableStateOf(false) }

        DsConfirmDialog(
            title = if (configPromptReason != null) stringResource(R.string.git_source_control_view_git_author_setup) else stringResource(R.string.git_source_control_view_git_configuration),
            confirmLabel = if (configPromptReason != null) stringResource(R.string.git_source_control_view_save_continue) else stringResource(R.string.claude_providers_page_save),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                if (configUserName.trim().isBlank() || configUserEmail.trim().isBlank()) {
                    AppToastHelper.showToast(context.getString(R.string.git_sc_author_empty))
                    return@DsConfirmDialog
                }
                scope.launch {
                    isOperating = true
                    val res = GitApiClient.setConfig(
                        projectPath = projPath,
                        userName = configUserName.trim(),
                        userEmail = configUserEmail.trim(),
                        pullRebase = configPullRebase.trim(),
                        remoteUrl = configRemoteUrl.trim(),
                        isGlobal = configIsGlobal
                    )
                    if (res.success) {
                        AppToastHelper.showToast(context.getString(R.string.git_sc_config_saved), ChatToastType.SUCCESS)
                        val wasPromptedForCommit = configPromptReason != null
                        showConfigDialog = false
                        configPromptReason = null
                        if (wasPromptedForCommit) {
                            showCommitDialog = true
                        }
                    } else {
                        executionError = Pair("配置更新失败", res.error.ifBlank { "无法保存 Git 配置。" })
                    }
                    isOperating = false
                }
            },
            onDismiss = {
                showConfigDialog = false
                configPromptReason = null
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (configPromptReason != null) {
                    DsHintBanner(
                        text = configPromptReason!!,
                        icon = DsRoundedIcons.About,
                        tone = DsStatusTone.WARNING
                    )
                }

                // user.name
                DsTextField(
                    value = configUserName,
                    onValueChange = { configUserName = it },
                    label = stringResource(R.string.git_source_control_view_author_name_user_name),
                    placeholder = stringResource(R.string.git_source_control_view_e_g_john_doe),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // user.email
                DsTextField(
                    value = configUserEmail,
                    onValueChange = { configUserEmail = it },
                    label = stringResource(R.string.git_source_control_view_author_email_user_email),
                    placeholder = stringResource(R.string.git_source_control_view_e_g_john_example_com),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // pull.rebase strategy
                Column {
                    Text(stringResource(R.string.git_source_control_view_pull_rebase_strategy_pull_rebase), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(3.dp))
                    Box {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                                .background(dsGroupedCardColor())
                                .border(
                                    AgclioDesign.borders.hairline,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                    RoundedCornerShape(AgclioDesign.radii.md)
                                )
                                .clickable { pullRebaseMenuOpen = true }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val label = when (configPullRebase) {
                                    "true" -> "变基（true）"
                                    "merges" -> "保留合并（merges）"
                                    "false" -> "合并 / 默认（false）"
                                    else -> if (configPullRebase.isNotBlank()) configPullRebase else "合并 / 默认（false）"
                                }
                                Text(label, fontSize = 13.sp)
                                Icon(DsRoundedIcons.Down, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }

                        DsAnchoredPopup(
                            expanded = pullRebaseMenuOpen,
                            onDismissRequest = { pullRebaseMenuOpen = false }
                        ) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.git_source_control_view_merge_default_false)) },
                                selected = configPullRebase == "false" || configPullRebase.isBlank(),
                                onClick = {
                                    configPullRebase = "false"
                                    pullRebaseMenuOpen = false
                                }
                            )
                            DsActionItem(
                                text = { Text(stringResource(R.string.git_source_control_view_rebase_true)) },
                                selected = configPullRebase == "true",
                                onClick = {
                                    configPullRebase = "true"
                                    pullRebaseMenuOpen = false
                                }
                            )
                            DsActionItem(
                                text = { Text(stringResource(R.string.git_source_control_view_preserve_merges_merges)) },
                                selected = configPullRebase == "merges",
                                onClick = {
                                    configPullRebase = "merges"
                                    pullRebaseMenuOpen = false
                                }
                            )
                        }
                    }
                }

                // Remote Origin URL
                DsTextField(
                    value = configRemoteUrl,
                    onValueChange = { configRemoteUrl = it },
                    label = stringResource(R.string.git_source_control_view_remote_origin_url),
                    placeholder = "https://github.com/user/repo.git",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Global Checkbox
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { configIsGlobal = !configIsGlobal }
                        .padding(vertical = 4.dp)
                ) {
                    DsCheckbox(
                        checked = configIsGlobal,
                        onCheckedChange = { configIsGlobal = it }
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Column {
                        Text(stringResource(R.string.git_source_control_view_save_as_global_config_global), fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                        Text(stringResource(R.string.git_source_control_view_applies_across_all_repositories_in_termux), fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    // 2. Execution Error / Output Dialog
    if (remoteJob != null || executionError != null) {
        val running = remoteJob != null
        val outputScroll = rememberScrollState()
        LaunchedEffect(remoteLog, running) {
            if (running) outputScroll.scrollTo(outputScroll.maxValue)
        }
        DsModalDialog(
            onDismissRequest = { if (!running) executionError = null },
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (running) {
                        DsActivityIndicator(modifier = Modifier.size(20.dp))
                    } else {
                        Icon(DsRoundedIcons.Error, contentDescription = null, tint = ai.antigem.theme.AppColors.danger)
                    }
                    Text(if (running) remoteTitle else executionError?.first.orEmpty(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                }
                DsInsetBlock(
                    radius = AgclioDesign.radii.sm,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                ) {
                    Text(
                        text = if (running) remoteLog.ifBlank { "等待 Git 输出…" } else executionError?.second.orEmpty(),
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .padding(10.dp)
                            .verticalScroll(outputScroll)
                    )
                }
                DsButton(
                    text = stringResource(if (running) R.string.accounts_ui_cancel else R.string.browser_screen_dismiss),
                    onClick = { if (running) remoteJob?.cancel() else executionError = null },
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.align(Alignment.End)
                )
            }
        }
    }

    // 3. Create New Branch Dialog
    if (showNewBranchDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_create_checkout_branch),
            confirmLabel = stringResource(R.string.workspace_folder_browser_dialog_create),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = newBranchName.trim().isNotBlank(),
            onConfirm = {
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                val name = newBranchName.trim()
                if (name.isNotBlank()) {
                    scope.launch {
                        isOperating = true
                        val ok = GitApiClient.checkoutBranch(projPath, name, create = true)
                        if (ok) {
                            refreshGitData()
                            AppToastHelper.showToast(context.getString(R.string.git_sc_branch_created, name), ChatToastType.SUCCESS)
                        } else {
                            AppToastHelper.showToast(context.getString(R.string.git_sc_failed_create_branch), ChatToastType.ERROR)
                        }
                        isOperating = false
                    }
                }
                showNewBranchDialog = false
            },
            onDismiss = { showNewBranchDialog = false }
        ) {
            DsTextField(
                value = newBranchName,
                onValueChange = { newBranchName = it },
                placeholder = stringResource(R.string.git_source_control_view_branch_name_e_g_feature_login),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // 4. Stash Changes Dialog
    if (showStashDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_stash_changes_2),
            confirmLabel = stringResource(R.string.git_source_control_view_stash),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                scope.launch {
                    isOperating = true
                    val ok = GitApiClient.stash(projPath, stashMessage.trim())
                    if (ok) {
                        refreshGitData()
                        AppToastHelper.showToast(context.getString(R.string.git_sc_changes_stashed), ChatToastType.SUCCESS)
                    } else {
                        AppToastHelper.showToast(context.getString(R.string.git_sc_stash_failed), ChatToastType.ERROR)
                    }
                    isOperating = false
                }
                showStashDialog = false
            },
            onDismiss = { showStashDialog = false }
        ) {
            DsTextField(
                value = stashMessage,
                onValueChange = { stashMessage = it },
                placeholder = stringResource(R.string.git_source_control_view_stash_message_optional),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // 5. Discard Single File Confirmation Dialog
    if (pendingDiscardFile != null) {
        val targetPath = pendingDiscardFile!!
        val fileName = File(targetPath).name
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_discard_changes),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_discard, fileName.toString()),
            confirmLabel = stringResource(R.string.git_source_control_view_discard),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                val filePath = pendingDiscardFile ?: return@DsConfirmDialog
                pendingDiscardFile = null
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                scope.launch {
                    isOperating = true
                    if (!GitApiClient.discard(projPath, listOf(filePath)))
                        executionError = Pair("丢弃失败", "无法丢弃选中的文件改动，请刷新仓库。")
                    refreshGitData()
                    isOperating = false
                }
            },
            onDismiss = { pendingDiscardFile = null }
        )
    }

    // 6. Discard All Unstaged Changes Confirmation Dialog
    if (showDiscardAllDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_discard_all_changes),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_discard_2),
            confirmLabel = stringResource(R.string.git_source_control_view_discard_all),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                showDiscardAllDialog = false
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                scope.launch {
                    isOperating = true
                    if (!GitApiClient.discard(projPath, emptyList()))
                        executionError = Pair("丢弃失败", "无法丢弃未暂存改动，请刷新仓库。")
                    refreshGitData()
                    isOperating = false
                }
            },
            onDismiss = { showDiscardAllDialog = false }
        )
    }

    // Discard All Untracked Files Confirmation Dialog
    if (showDiscardAllUntrackedDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_discard_untracked_files),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_delete),
            confirmLabel = stringResource(R.string.git_source_control_view_discard_untracked),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                showDiscardAllUntrackedDialog = false
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                val untrackedPaths = status?.untrackedFiles?.map { it.path } ?: emptyList()
                scope.launch {
                    isOperating = true
                    if (untrackedPaths.isNotEmpty() && !GitApiClient.discard(projPath, untrackedPaths))
                        executionError = Pair("删除失败", "部分未跟踪文件可能未删除，请刷新仓库。")
                    refreshGitData()
                    isOperating = false
                }
            },
            onDismiss = { showDiscardAllUntrackedDialog = false }
        )
    }

    // Unstage All Confirmation Dialog
    if (showUnstageAllDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_unstage_all_changes),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_unstage),
            confirmLabel = stringResource(R.string.git_source_control_view_unstage_all),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showUnstageAllDialog = false
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                scope.launch {
                    isOperating = true
                    val stagedPaths = status?.stagedFiles?.map { it.path } ?: emptyList()
                    GitApiClient.unstage(projPath, stagedPaths)
                    refreshGitData()
                    isOperating = false
                }
            },
            onDismiss = { showUnstageAllDialog = false }
        )
    }

    // 7. Git Pull Confirmation Dialog
    if (showPullDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_git_pull),
            message = stringResource(R.string.git_source_control_view_pull_latest_changes_from_the_remote_repository),
            confirmLabel = stringResource(R.string.git_source_control_view_pull),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showPullDialog = false
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                runRemote(projPath, false)
            },
            onDismiss = { showPullDialog = false }
        )
    }

    // 8. Git Push Confirmation Dialog
    if (showPushDialog) {
        val unpushedCount = status?.unpushedCount ?: status?.ahead ?: 0
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_git_push),
            message = if (unpushedCount > 0) {
                stringResource(R.string.git_source_control_view_push_unpushed_commit_on_branch_to_the, unpushedCount.toString(), (if (unpushedCount > 1) "s" else "").toString(), (status?.branch ?: "HEAD").toString())
            } else {
                stringResource(R.string.git_source_control_view_push_committed_changes_on_branch_to_the, (status?.branch ?: "HEAD").toString())
            },
            confirmLabel = if (unpushedCount > 0) stringResource(R.string.git_source_control_view_push_2, unpushedCount.toString()) else stringResource(R.string.git_source_control_view_push),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showPushDialog = false
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                runRemote(projPath, true)
            },
            onDismiss = { showPushDialog = false }
        )
    }

    // 9. Commit Confirmation Dialog
    if (showCommitDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_confirm_commit),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_commit),
            confirmLabel = stringResource(R.string.git_source_control_view_commit),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                showCommitDialog = false
                val projPath = activeProject?.path ?: return@DsConfirmDialog
                scope.launch {
                    isOperating = true
                    if (status?.stagedFiles.isNullOrEmpty()) {
                        GitApiClient.stage(projPath, emptyList())
                    }
                    val res = GitApiClient.commitDetailed(projPath, commitMessage.trim())
                    if (res.success) {
                        commitMessage = ""
                        refreshGitData()
                        AppToastHelper.showToast(context.getString(R.string.git_sc_committed_success), ChatToastType.SUCCESS)
                    } else {
                        val err = res.error.takeIf { it.isNotBlank() } ?: "提交失败"
                        AppToastHelper.showToast(err, ChatToastType.ERROR, longDuration = true)
                    }
                    isOperating = false
                }
            },
            onDismiss = { showCommitDialog = false }
        ) {
            DsInsetBlock(
                radius = AgclioDesign.radii.sm,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = commitMessage.trim(),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(8.dp)
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    count: Int,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    actions: @Composable (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsDisclosureHeader(
            title = title,
            expanded = isExpanded,
            onToggle = onToggle,
            summary = count.toString(),
            compact = true,
            modifier = Modifier.weight(1f)
        )
        actions?.invoke()
    }
}

@Composable
private fun GitFileRow(
    file: GitFileStatus,
    onClick: () -> Unit,
    onAction: () -> Unit,
    actionIcon: androidx.compose.ui.graphics.vector.ImageVector,
    actionDesc: String,
    onDiscard: (() -> Unit)? = null
) {
    val fileName = remember(file.path) { File(file.path).name }
    val parentDir = remember(file.path) { File(file.path).parent ?: "" }

    val (statusBg, statusFg) = when (file.status) {
        "M" -> Pair(ai.antigem.theme.AppColors.warningContainer, ai.antigem.theme.AppColors.warning)
        "A", "U" -> Pair(ai.antigem.theme.AppColors.successContainer, ai.antigem.theme.AppColors.success)
        "D" -> Pair(ai.antigem.theme.AppColors.dangerContainer, ai.antigem.theme.AppColors.danger)
        "R" -> Pair(ai.antigem.theme.AppColors.infoContainer, ai.antigem.theme.AppColors.info)
        else -> Pair(ai.antigem.theme.AppColors.fill, ai.antigem.theme.AppColors.textSecondary)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable { onClick() }
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Status badge (M, A, D, U)
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(3.dp))
                .background(statusBg)
        ) {
            Text(
                text = file.status,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = statusFg,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
            )
        }

        Spacer(modifier = Modifier.width(6.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = fileName,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (parentDir.isNotBlank()) {
                Text(
                    text = parentDir,
                    fontSize = 10.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (onDiscard != null) {
            DsIconButton(
                icon = DsRoundedIcons.Undo,
                label = stringResource(R.string.git_source_control_view_discard),
                onClick = onDiscard,
                modifier = Modifier.size(32.dp),
                tint = ai.antigem.theme.AppColors.danger,
                iconSize = DsRoundedIcons.fileTreeSize
            )
        }

        DsIconButton(
            icon = actionIcon,
            label = actionDesc,
            onClick = onAction,
            modifier = Modifier.size(32.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            iconSize = DsRoundedIcons.fileTreeSize
        )
    }
}

internal fun buildRemoteCommitWebUrl(remoteUrl: String, hash: String): String? {
    val trimmed = remoteUrl.trim().removeSuffix("/").removeSuffix(".git")
    val cleanHash = hash.trim()
    if (trimmed.isEmpty() || cleanHash.isEmpty()) return null
    val base = when {
        trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> {
            // Strip embedded credentials if any (e.g. https://token@github.com/owner/repo)
            val schemeEnd = trimmed.indexOf("://") + 3
            val rest = trimmed.substring(schemeEnd)
            val at = rest.indexOf('@')
            val slash = rest.indexOf('/')
            if (at in 0 until slash) trimmed.substring(0, schemeEnd) + rest.substring(at + 1) else trimmed
        }
        trimmed.startsWith("ssh://", ignoreCase = true) -> {
            val rest = trimmed.substring(6).substringAfter('@')
            val slash = rest.indexOf('/')
            if (slash <= 0) return null
            val host = rest.substring(0, slash).substringBefore(':')
            val path = rest.substring(slash + 1)
            "https://$host/$path"
        }
        trimmed.contains('@') && trimmed.contains(':') -> {
            val afterAt = trimmed.substringAfter('@')
            val host = afterAt.substringBefore(':')
            val path = afterAt.substringAfter(':').removePrefix("/")
            if (host.isBlank() || path.isBlank()) return null
            "https://$host/$path"
        }
        else -> return null
    }
    val lower = base.lowercase()
    return when {
        "bitbucket.org/" in lower -> "$base/commits/$cleanHash"
        "gitlab.com/" in lower || "/gitlab/" in lower -> "$base/-/commit/$cleanHash"
        else -> "$base/commit/$cleanHash"
    }
}

/** Open the commit detail bottom sheet for an explicit, conversation-owned reference. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CommitReferenceDialog(reference: IdeDaemonManager.CommitReference, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    var resolvedProjectPath by remember(reference) { mutableStateOf(reference.projectPath) }
    var webCommitUrl by remember(reference) { mutableStateOf<String?>(null) }
    var details by remember(reference) { mutableStateOf<GitCommitDetails?>(null) }
    var loading by remember(reference) { mutableStateOf(true) }
    var openingDiff by remember(reference) { mutableStateOf(false) }
    var error by remember(reference) { mutableStateOf<String?>(null) }
    var reloadNonce by remember(reference) { mutableIntStateOf(0) }

    fun sameConnection() = reference.connectionScope == ai.antigem.data.local.RustPublicServices.gitConnectionScope()
    fun copyHash(hash: String, label: String = "已复制 $hash") {
        clipboard.setText(AnnotatedString(hash))
        AppToastHelper.showToast(label, ChatToastType.SUCCESS)
    }

    LaunchedEffect(reference, reloadNonce) {
        loading = true
        error = null
        var effectivePath = reference.projectPath
        var loaded = if (sameConnection()) GitApiClient.getCommitDetails(effectivePath, reference.hash) else null
        val fallbackProject = IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf {
            it.isNotBlank() && it != effectivePath
        }
        if (loaded == null && fallbackProject != null && sameConnection()) {
            val fallbackLoaded = GitApiClient.getCommitDetails(fallbackProject, reference.hash)
            if (fallbackLoaded != null) {
                effectivePath = fallbackProject
                loaded = fallbackLoaded
            }
        }
        val remoteUrl = if (sameConnection()) {
            GitApiClient.getConfig(effectivePath)?.remoteUrl?.takeIf { it.isNotBlank() }
                ?: fallbackProject?.let { GitApiClient.getConfig(it)?.remoteUrl?.takeIf { u -> u.isNotBlank() } }
        } else null
        if (sameConnection()) {
            resolvedProjectPath = effectivePath
            details = loaded
            webCommitUrl = remoteUrl?.let { buildRemoteCommitWebUrl(it, loaded?.hash ?: reference.hash) }
        } else {
            details = null
            webCommitUrl = null
        }
        loading = false
        if (details == null) error = "当前仓库无法解析此提交：${reference.hash}"
    }

    val displayHash = details?.shortHash?.ifBlank { reference.hash.take(7) } ?: reference.hash
    val sheetFraction = if (!loading && details == null && error != null) 0.56f else 0.82f
    val scheme = MaterialTheme.colorScheme
    val cardColor = scheme.surfaceContainerHigh
    val hairlineBorder = scheme.outlineVariant.copy(alpha = 0.45f)

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        containerColor = dsGroupedCardColor()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(sheetFraction)
                .navigationBarsPadding()
        ) {
            // Pinned Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .background(AppColors.primary.copy(alpha = 0.14f))
                        .border(AgclioDesign.borders.hairline, AppColors.primary.copy(alpha = 0.25f), RoundedCornerShape(AgclioDesign.radii.sm)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Branch,
                        contentDescription = null,
                        tint = AppColors.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                    ) {
                        Text(
                            text = "Git 提交",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(cardColor)
                                .border(AgclioDesign.borders.hairline, hairlineBorder, RoundedCornerShape(6.dp))
                                .clickable { copyHash(displayHash) }
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = displayHash,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = AppColors.primary,
                                maxLines = 1
                            )
                            Icon(
                                imageVector = DsRoundedIcons.Copy,
                                contentDescription = "复制 Hash",
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                    Text(
                        text = resolvedProjectPath,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                webCommitUrl?.takeIf { details != null }?.let { url ->
                    DsCircleIconButton(
                        icon = DsRoundedIcons.External,
                        contentDescription = "在浏览器打开",
                        onClick = {
                            runCatching { uriHandler.openUri(url) }
                                .onFailure { AppToastHelper.showToast("无法打开提交链接", ChatToastType.ERROR) }
                        },
                        size = 36.dp,
                        iconSize = AgclioDesign.iconSizes.sm,
                        containerColor = cardColor,
                        contentColor = scheme.onSurfaceVariant,
                        shadowElevation = 0.dp,
                        border = null
                    )
                }
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = "关闭",
                    onClick = onDismiss,
                    size = 36.dp,
                    iconSize = AgclioDesign.iconSizes.sm,
                    containerColor = cardColor,
                    contentColor = scheme.onSurfaceVariant,
                    shadowElevation = 0.dp,
                    border = null
                )
            }

            DsHairlineDivider()

            // Scrollable Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                when {
                    loading -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            DsActivityIndicator(modifier = Modifier.size(24.dp))
                            Text(
                                text = "正在读取提交详情…",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                    details == null -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = AgclioDesign.spacing.lg),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                                    .background(AppColors.dangerContainer)
                                    .border(AgclioDesign.borders.hairline, AppColors.danger.copy(alpha = 0.3f), RoundedCornerShape(AgclioDesign.radii.md)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Error,
                                    contentDescription = null,
                                    tint = AppColors.danger,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Text(
                                text = "当前仓库无法解析此提交",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = scheme.onSurface,
                                textAlign = TextAlign.Center
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(AppColors.dangerContainer)
                                    .border(AgclioDesign.borders.hairline, AppColors.danger.copy(alpha = 0.25f), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = reference.hash,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = AppColors.danger
                                )
                            }
                            Text(
                                text = "该提交可能尚未拉取到本地、位于其他分支，或当前仓库为浅克隆未包含此历史记录。",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md)
                            )
                            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
                            webCommitUrl?.let { url ->
                                val isGitHub = "github.com/" in url.lowercase()
                                DsButton(
                                    text = if (isGitHub) "在 GitHub 打开" else "在浏览器查看",
                                    onClick = {
                                        runCatching { uriHandler.openUri(url) }
                                            .onFailure { AppToastHelper.showToast("无法打开提交链接", ChatToastType.ERROR) }
                                    },
                                    kind = DsButtonKind.PRIMARY,
                                    leadingIcon = DsRoundedIcons.External,
                                    size = DsButtonSize.COMPACT,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                DsButton(
                                    text = "重新查询",
                                    onClick = { reloadNonce++ },
                                    kind = if (webCommitUrl == null) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                                    leadingIcon = DsRoundedIcons.Refresh,
                                    size = DsButtonSize.COMPACT,
                                    modifier = Modifier.weight(1f)
                                )
                                DsButton(
                                    text = "复制 Hash",
                                    onClick = { copyHash(reference.hash) },
                                    kind = DsButtonKind.SECONDARY,
                                    leadingIcon = DsRoundedIcons.Copy,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                        }
                    }
                    else -> {
                        val commit = details!!
                        error?.let { errText ->
                            Text(
                                text = errText,
                                style = MaterialTheme.typography.bodySmall,
                                color = AppColors.danger,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                    .background(AppColors.dangerContainer)
                                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
                            )
                        }

                        // Commit Summary Card
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                                .background(cardColor)
                                .border(AgclioDesign.borders.hairline, hairlineBorder, RoundedCornerShape(AgclioDesign.radii.md))
                                .padding(AgclioDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Text(
                                text = commit.subject.ifBlank { "(无提交说明)" },
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface
                            )
                            if (commit.body.isNotBlank()) {
                                Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                                    Box(
                                        modifier = Modifier
                                            .width(2.dp)
                                            .fillMaxHeight()
                                            .padding(vertical = 2.dp)
                                            .background(scheme.outlineVariant.copy(alpha = 0.7f))
                                    )
                                    Text(
                                        text = commit.body.trim(),
                                        fontSize = 12.5.sp,
                                        lineHeight = 18.sp,
                                        color = scheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = AgclioDesign.spacing.sm)
                                    )
                                }
                            }
                            DsHairlineDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(AppColors.primary.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = commit.author.trim().take(2).ifBlank { "?" },
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AppColors.primary,
                                        maxLines = 1
                                    )
                                }
                                Text(
                                    text = commit.author.ifBlank { "未知作者" },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = commit.date,
                                    fontSize = 11.5.sp,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }

                        // Changed Files Section
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.git_source_control_view_changed_files, commit.changedFiles.size.toString()),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurfaceVariant
                            )
                            if (openingDiff) {
                                DsActivityIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            }
                        }

                        if (commit.changedFiles.isEmpty()) {
                            Text(
                                text = stringResource(R.string.git_source_control_view_no_changed_files_in_this_commit),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                commit.changedFiles.forEach { fileChange ->
                                    val (badgeBg, badgeFg) = when (fileChange.status) {
                                        "M" -> Pair(AppColors.warningContainer, AppColors.warning)
                                        "A" -> Pair(AppColors.successContainer, AppColors.success)
                                        "D" -> Pair(AppColors.dangerContainer, AppColors.danger)
                                        else -> Pair(AppColors.fill, AppColors.textSecondary)
                                    }
                                    val fileName = fileChange.path.substringAfterLast('/')
                                    val parentDir = fileChange.path.substringBeforeLast('/', "")
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                            .background(cardColor)
                                            .border(AgclioDesign.borders.hairline, hairlineBorder, RoundedCornerShape(AgclioDesign.radii.sm))
                                            .clickable(enabled = !openingDiff) {
                                                scope.launch {
                                                    openingDiff = true
                                                    error = null
                                                    val diff = if (sameConnection())
                                                        GitApiClient.getCommitFileDiff(resolvedProjectPath, commit.hash, fileChange.path) else null
                                                    openingDiff = false
                                                    if (diff != null && sameConnection()) {
                                                        IdeDaemonManager.setActiveProject(
                                                            ProjectItem(
                                                                name = resolvedProjectPath.substringAfterLast('/'),
                                                                path = resolvedProjectPath
                                                            )
                                                        )
                                                        val path = if (fileChange.path.startsWith("/")) fileChange.path
                                                            else "${resolvedProjectPath.trimEnd('/')}/${fileChange.path}"
                                                        IdeDaemonManager.openDiffTab(path, diff, false, commit.hash)
                                                        onDismiss()
                                                    } else {
                                                        error = "无法读取该提交的文件变更"
                                                    }
                                                }
                                            }
                                            .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(badgeBg),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = fileChange.status,
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = badgeFg
                                            )
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(1.dp)
                                        ) {
                                            Text(
                                                text = fileName,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = scheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (parentDir.isNotEmpty()) {
                                                Text(
                                                    text = parentDir,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 10.5.sp,
                                                    color = scheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        Icon(
                                            imageVector = DsRoundedIcons.Right,
                                            contentDescription = null,
                                            tint = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Pinned Footer
            DsHairlineDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                if (details != null) {
                    DsButton(
                        text = "复制完整 SHA",
                        onClick = { copyHash(details!!.hash, "已复制完整 SHA") },
                        kind = DsButtonKind.TEXT,
                        leadingIcon = DsRoundedIcons.Copy,
                        size = DsButtonSize.COMPACT
                    )
                } else {
                    Spacer(modifier = Modifier.width(1.dp))
                }
                DsButton(
                    text = "关闭",
                    onClick = onDismiss,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT
                )
            }
        }
    }
}

@Composable
private fun CommitLogRow(
    commit: GitCommitLog,
    isExpanded: Boolean = false,
    details: GitCommitDetails? = null,
    isLoadingDetails: Boolean = false,
    onToggle: () -> Unit = {},
    onOpenFileDiff: (filePath: String) -> Unit = {}
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .background(if (isExpanded) dsSoftSelectedFill() else Color.Transparent)
            .clickable { onToggle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Text(
                        text = commit.shortHash,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = AppColors.primary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
                if (commit.isUnpushed) {
                    Spacer(modifier = Modifier.width(4.dp))
                    DsStatusPill(
                        label = stringResource(R.string.git_source_control_view_not_pushed),
                        tone = DsStatusTone.WARNING,
                        icon = DsRoundedIcons.Disconnected
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = commit.author,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = commit.date,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = if (isExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = commit.message,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (isExpanded) 4 else 2,
                overflow = TextOverflow.Ellipsis
            )

            // Expanded Commit Details
            DsExpandableContent(expanded = isExpanded) {
                Column {
                    Spacer(modifier = Modifier.height(6.dp))
                    DsHairlineDivider()
                    Spacer(modifier = Modifier.height(6.dp))

                    if (isLoadingDetails) {
                        Box(modifier = Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                            DsActivityIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    } else if (details != null) {
                        if (details.body.isNotBlank()) {
                            Text(
                                text = details.body,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 4.dp)
                            )
                        }

                        if (details.changedFiles.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.git_source_control_view_changed_files, details.changedFiles.size.toString()),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                            )

                            details.changedFiles.forEach { fileChange ->
                                val (badgeBg, badgeFg) = when (fileChange.status) {
                                    "M" -> Pair(ai.antigem.theme.AppColors.warningContainer, ai.antigem.theme.AppColors.warning)
                                    "A" -> Pair(ai.antigem.theme.AppColors.successContainer, ai.antigem.theme.AppColors.success)
                                    "D" -> Pair(ai.antigem.theme.AppColors.dangerContainer, ai.antigem.theme.AppColors.danger)
                                    else -> Pair(ai.antigem.theme.AppColors.fill, ai.antigem.theme.AppColors.textSecondary)
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable { onOpenFileDiff(fileChange.path) }
                                        .padding(vertical = 3.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(Modifier.clip(RoundedCornerShape(3.dp)).background(badgeBg)) {
                                        Text(
                                            text = fileChange.status,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = badgeFg,
                                            modifier = Modifier.padding(horizontal = 3.dp, vertical = 0.5.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = fileChange.path,
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = stringResource(R.string.git_source_control_view_no_changed_files_in_this_commit),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
            }

            DsHairlineDivider(modifier = Modifier.padding(top = 4.dp))
        }
    }
}
