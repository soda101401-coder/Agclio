package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.GitBranchInfo
import ai.antigem.data.daemon.GitCommitLog
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsMorphingContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    var statusReadCompleted by remember { mutableStateOf(false) }
    var branches by remember { mutableStateOf<List<GitBranchInfo>>(emptyList()) }
    var commitLogs by remember { mutableStateOf<List<GitCommitLog>>(emptyList()) }

    var isLoading by remember { mutableStateOf(false) }
    var isOperating by remember { mutableStateOf(false) }

    var commitMessage by remember { mutableStateOf("") }

    var showNewBranchDialog by remember { mutableStateOf(false) }
    var newBranchName by remember { mutableStateOf("") }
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
                val result = GitApiClient.getStatus(projPath)
                status = result
                statusReadCompleted = true
                if (result?.isGitRepo == true && result.error.isNullOrBlank()) {
                    branches = GitApiClient.getBranches(projPath)
                    commitLogs = GitApiClient.getLog(projPath, 20)
                } else {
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
            val logBuffer = StringBuilder()
            val logLock = Any()
            var logFlushJob: Job? = null
            if (live) {
                logFlushJob = scope.launch {
                    while (true) {
                        delay(70L)
                        if (remoteJob === job && job?.isActive == true) {
                            val snapshot = synchronized(logLock) {
                                if (logBuffer.isNotEmpty()) logBuffer.toString() else null
                            }
                            if (snapshot != null && snapshot != remoteLog) {
                                remoteLog = snapshot
                            }
                        }
                    }
                }
            }
            val output: ((String) -> Unit)? = if (live) { line ->
                synchronized(logLock) {
                    logBuffer.append(line).append('\n')
                    if (logBuffer.length > 24_000) {
                        logBuffer.delete(0, logBuffer.length - 24_000)
                    }
                }
            } else null
            try {
                val result = if (push) GitApiClient.pushDetailed(project, output) else GitApiClient.pullDetailed(project, output)
                if (result.success) {
                    AppToastHelper.showToast(context.getString(if (push) R.string.git_sc_push_success else R.string.git_sc_pull_success), ChatToastType.SUCCESS)
                } else {
                    executionError = Pair(
                        context.getString(if (push) R.string.ide_git_push_failed else R.string.ide_git_pull_failed),
                        result.error.ifBlank { result.output }.ifBlank { context.getString(R.string.ide_git_operation_failed) },
                    )
                }
            } catch (cancelled: CancellationException) {
                if (live && remoteJob === job) {
                    executionError = Pair(
                        context.getString(R.string.ide_git_cancel_requested),
                        context.getString(R.string.ide_git_cancel_check_remote),
                    )
                }
                throw cancelled
            } finally {
                logFlushJob?.cancel()
                remoteJob = null
                remoteLog = ""
                isOperating = false
                refreshGitData()
            }
        }
    }

    // Initial load & Project switch
    val routeSettled by ai.antigem.ui.designsystem.rememberRouteMotionSettled()
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(activeProject?.path, isVisible, routeSettled, lifecycleOwner) {
        if (!isVisible || !routeSettled || activeProject == null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            delay(60L)
            refreshGitData()
            try {
                while (true) {
                    delay(3000)
                    if (refreshJob?.isActive == true || isOperating) continue
                    val projPath = activeProject.path
                    val refreshBeforePoll = refreshJob
                    val freshStatus = GitApiClient.getStatus(projPath)
                    if (refreshJob !== refreshBeforePoll || refreshJob?.isActive == true || isOperating) continue
                    if (!statusReadCompleted || freshStatus != status) {
                        status = freshStatus
                        statusReadCompleted = true
                        if (freshStatus?.isGitRepo == true && freshStatus.error.isNullOrBlank()) {
                            val freshBranches = GitApiClient.getBranches(projPath)
                            val freshLogs = GitApiClient.getLog(projPath, 20)
                            if (refreshJob === refreshBeforePoll && !isOperating) {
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

    val statusDisplay = gitStatusDisplay(status, statusReadCompleted)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        // --- 1. Branch & Sync Header ---
        GitSourceControlHeader(
            status = status,
            branches = branches,
            onOpenNewBranchDialog = {
                newBranchName = ""
                showNewBranchDialog = true
            },
            onCheckoutBranch = { branchName ->
                val projPath = activeProject?.path ?: return@GitSourceControlHeader
                scope.launch {
                    isOperating = true
                    val ok = GitApiClient.checkoutBranch(projPath, branchName, create = false)
                    if (ok) {
                        refreshGitData()
                        AppToastHelper.showToast(context.getString(R.string.git_sc_switched_branch, branchName), ChatToastType.SUCCESS)
                    } else {
                        AppToastHelper.showToast(context.getString(R.string.git_sc_failed_switch_branch), ChatToastType.ERROR)
                    }
                    isOperating = false
                }
            },
            onOpenPullDialog = { showPullDialog = true },
            onOpenPushDialog = { showPushDialog = true },
            onOpenStashDialog = {
                stashMessage = ""
                showStashDialog = true
            },
            onPopStash = {
                val projPath = activeProject?.path ?: return@GitSourceControlHeader
                scope.launch {
                    isOperating = true
                    val ok = GitApiClient.stashPop(projPath)
                    refreshGitData()
                    AppToastHelper.showToast(
                        context.getString(if (ok) R.string.git_sc_stash_applied else R.string.git_sc_stash_pop_failed),
                        if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR
                    )
                    isOperating = false
                }
            },
            onOpenConfig = {
                val projPath = activeProject?.path ?: return@GitSourceControlHeader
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
            }
        )

        Spacer(modifier = Modifier.height(12.dp))

        // --- NON-GIT REPOSITORY VIEW ---
        DsMorphingContent(
            targetState = statusDisplay == GitStatusDisplay.NON_REPOSITORY,
            modifier = Modifier.fillMaxWidth().weight(1f),
            label = "git_source_control_repo_state"
        ) { isNonRepo ->
            if (isNonRepo) {
                GitNonRepoEmptyState(
                onInitRepo = {
                    if (isOperating) return@GitNonRepoEmptyState
                    val projPath = activeProject?.path ?: return@GitNonRepoEmptyState
                    scope.launch {
                        isOperating = true
                        val res = GitApiClient.initRepo(projPath)
                        if (res.success) {
                            AppToastHelper.showToast(context.getString(R.string.git_sc_repo_initialized), ChatToastType.SUCCESS)
                            refreshGitData()
                        } else {
                            executionError = Pair(
                                context.getString(R.string.ide_git_init_failed),
                                res.error.ifBlank { context.getString(R.string.ide_git_init_failed_detail) },
                            )
                        }
                        isOperating = false
                    }
                }
            )
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    GitSourceControlChangesPanel(
                activeProject = activeProject,
                status = status,
                statusDisplay = statusDisplay,
                isLoadingStatus = isLoading,
                commitLogs = commitLogs,
                isOperating = isOperating,
                commitMessage = commitMessage,
                onCommitMessageChange = { commitMessage = it },
                onCommitClick = {
                    if (commitMessage.isBlank()) {
                        AppToastHelper.showToast(context.getString(R.string.git_sc_enter_commit_message))
                        return@GitSourceControlChangesPanel
                    }
                    val projPath = activeProject?.path ?: return@GitSourceControlChangesPanel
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
                            configPromptReason = context.getString(R.string.ide_git_author_required)
                            showConfigDialog = true
                        } else {
                            showCommitDialog = true
                        }
                    }
                },
                onOpenFileDiff = onOpenFileDiff,
                onRefreshGitData = ::refreshGitData,
                onCommitLogsLoaded = { commitLogs = it },
                onRequestUnstageAll = { showUnstageAllDialog = true },
                onRequestDiscardAll = { showDiscardAllDialog = true },
                onRequestDiscardAllUntracked = { showDiscardAllUntrackedDialog = true },
                onRequestDiscardFile = { pendingDiscardFile = it }
                    )
                }
            }
        }
    }

    // --- DIALOGS ---

    // 1. Git Config Dialog
    if (showConfigDialog) {
        GitConfigDialog(
            configPromptReason = configPromptReason,
            configUserName = configUserName,
            onConfigUserNameChange = { configUserName = it },
            configUserEmail = configUserEmail,
            onConfigUserEmailChange = { configUserEmail = it },
            configPullRebase = configPullRebase,
            onConfigPullRebaseChange = { configPullRebase = it },
            configRemoteUrl = configRemoteUrl,
            onConfigRemoteUrlChange = { configRemoteUrl = it },
            configIsGlobal = configIsGlobal,
            onConfigIsGlobalChange = { configIsGlobal = it },
            onConfirm = {
                val projPath = activeProject?.path ?: return@GitConfigDialog
                if (configUserName.trim().isBlank() || configUserEmail.trim().isBlank()) {
                    AppToastHelper.showToast(context.getString(R.string.git_sc_author_empty))
                    return@GitConfigDialog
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
                        executionError = Pair(
                            context.getString(R.string.ide_git_config_failed),
                            res.error.ifBlank { context.getString(R.string.ide_git_config_failed_detail) },
                        )
                    }
                    isOperating = false
                }
            },
            onDismiss = {
                showConfigDialog = false
                configPromptReason = null
            }
        )
    }

    // 2. Execution Error / Output Dialog
    if (remoteJob != null || executionError != null) {
        GitExecutionOutputDialog(
            remoteJob = remoteJob,
            remoteTitle = remoteTitle,
            remoteLog = remoteLog,
            executionError = executionError,
            onCancelRemote = { remoteJob?.cancel() },
            onDismissError = { executionError = null }
        )
    }

    // 3. Create New Branch Dialog
    if (showNewBranchDialog) {
        GitNewBranchDialog(
            newBranchName = newBranchName,
            onNewBranchNameChange = { newBranchName = it },
            onConfirm = {
                val projPath = activeProject?.path ?: return@GitNewBranchDialog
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
        )
    }

    // 4. Stash Changes Dialog
    if (showStashDialog) {
        GitStashDialog(
            stashMessage = stashMessage,
            onStashMessageChange = { stashMessage = it },
            onConfirm = {
                val projPath = activeProject?.path ?: return@GitStashDialog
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
        )
    }

    // 5–6. Discard & Unstage Confirmation Dialogs
    GitDiscardConfirmDialogs(
        pendingDiscardFile = pendingDiscardFile,
        onConfirmDiscardFile = { filePath ->
            pendingDiscardFile = null
            val projPath = activeProject?.path ?: return@GitDiscardConfirmDialogs
            scope.launch {
                isOperating = true
                if (!GitApiClient.discard(projPath, listOf(filePath)))
                    executionError = Pair(
                        context.getString(R.string.ide_git_discard_failed),
                        context.getString(R.string.ide_git_discard_file_detail),
                    )
                refreshGitData()
                isOperating = false
            }
        },
        onDismissDiscardFile = { pendingDiscardFile = null },
        showDiscardAllDialog = showDiscardAllDialog,
        onConfirmDiscardAll = {
            showDiscardAllDialog = false
            val projPath = activeProject?.path ?: return@GitDiscardConfirmDialogs
            scope.launch {
                isOperating = true
                if (!GitApiClient.discard(projPath, emptyList()))
                    executionError = Pair(
                        context.getString(R.string.ide_git_discard_failed),
                        context.getString(R.string.ide_git_discard_unstaged_detail),
                    )
                refreshGitData()
                isOperating = false
            }
        },
        onDismissDiscardAll = { showDiscardAllDialog = false },
        showDiscardAllUntrackedDialog = showDiscardAllUntrackedDialog,
        onConfirmDiscardAllUntracked = {
            showDiscardAllUntrackedDialog = false
            val projPath = activeProject?.path ?: return@GitDiscardConfirmDialogs
            val untrackedPaths = status?.untrackedFiles?.map { it.path } ?: emptyList()
            scope.launch {
                isOperating = true
                if (untrackedPaths.isNotEmpty() && !GitApiClient.discard(projPath, untrackedPaths))
                    executionError = Pair(
                        context.getString(R.string.ide_git_delete_failed),
                        context.getString(R.string.ide_git_delete_untracked_detail),
                    )
                refreshGitData()
                isOperating = false
            }
        },
        onDismissDiscardAllUntracked = { showDiscardAllUntrackedDialog = false },
        showUnstageAllDialog = showUnstageAllDialog,
        onConfirmUnstageAll = {
            showUnstageAllDialog = false
            val projPath = activeProject?.path ?: return@GitDiscardConfirmDialogs
            scope.launch {
                isOperating = true
                val stagedPaths = status?.stagedFiles?.map { it.path } ?: emptyList()
                GitApiClient.unstage(projPath, stagedPaths)
                refreshGitData()
                isOperating = false
            }
        },
        onDismissUnstageAll = { showUnstageAllDialog = false }
    )

    // 7–9. Pull, Push & Commit Confirmation Dialogs
    GitRemoteAndCommitConfirmDialogs(
        status = status,
        commitMessage = commitMessage,
        showPullDialog = showPullDialog,
        onConfirmPull = {
            showPullDialog = false
            val projPath = activeProject?.path ?: return@GitRemoteAndCommitConfirmDialogs
            runRemote(projPath, false)
        },
        onDismissPull = { showPullDialog = false },
        showPushDialog = showPushDialog,
        onConfirmPush = {
            showPushDialog = false
            val projPath = activeProject?.path ?: return@GitRemoteAndCommitConfirmDialogs
            runRemote(projPath, true)
        },
        onDismissPush = { showPushDialog = false },
        showCommitDialog = showCommitDialog,
        onConfirmCommit = {
            showCommitDialog = false
            val projPath = activeProject?.path ?: return@GitRemoteAndCommitConfirmDialogs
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
                    val err = res.error.takeIf { it.isNotBlank() } ?: context.getString(R.string.agclio_git_workbench_commit_failed)
                    AppToastHelper.showToast(err, ChatToastType.ERROR, longDuration = true)
                }
                isOperating = false
            }
        },
        onDismissCommit = { showCommitDialog = false }
    )
}
