package ai.antigem.ui.components

import androidx.compose.foundation.border
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsObjectRow
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import ai.antigem.data.daemon.ProjectItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File


private val GIT_ANSI_REGEX = Regex("\u001B\\[[;\\d]*m")
private val GIT_PROGRESS_PERCENT_REGEX = Regex("^\\s*([^:\\r\\n]+?):\\s*(\\d{1,3})%\\b")
private data class GitCloneProgress(val label: String, val fraction: Float)
private fun parseGitCloneProgress(rawLine: String): GitCloneProgress? {
    val clean = rawLine.replace(GIT_ANSI_REGEX, "").trim()
    val match = GIT_PROGRESS_PERCENT_REGEX.find(clean) ?: return null
    val phase = match.groupValues[1].trim()
    val pct = match.groupValues[2].toIntOrNull()?.coerceIn(0, 100) ?: return null
    return GitCloneProgress(label = phase, fraction = pct / 100f)
}

private const val CLONED_PATH_MARKER = "ANTIGEM_CLONED_PATH="

/** The folder name git gives a clone of [url]: "https://github.com/a/my-repo.git" → "my-repo". */
private fun repoNameOf(url: String): String =
    url.trim().trimEnd('/').substringAfterLast('/').removeSuffix(".git")

private enum class GitClonePane { Form, RepositoryPicker, Output }

private enum class GitCloneFailureKind {
    RUNTIME_UNAVAILABLE,
    AUTH,
    ALREADY_EXISTS,
    NETWORK,
}

private fun classifyCloneFailure(logs: List<String>, runtimeUnavailable: Boolean): GitCloneFailureKind? {
    if (runtimeUnavailable) return GitCloneFailureKind.RUNTIME_UNAVAILABLE
    val combined = logs.joinToString("\n").lowercase()
    return when {
        combined.contains("rust git") ||
            combined.contains("not installed") ||
            combined.contains("linux environment is missing") ||
            combined.contains("unavailable") -> GitCloneFailureKind.RUNTIME_UNAVAILABLE
        combined.contains("authentication failed") ||
            combined.contains("could not read username") ||
            combined.contains("permission denied") ||
            combined.contains("401") ||
            combined.contains("403") -> GitCloneFailureKind.AUTH
        combined.contains("already exists") -> GitCloneFailureKind.ALREADY_EXISTS
        combined.contains("could not resolve host") ||
            combined.contains("timed out") ||
            combined.contains("connection refused") -> GitCloneFailureKind.NETWORK
        else -> null
    }
}

/**
 * Clones a repository using the selected local Rust-backed Git runtime or the remote Bridge,
 * showing live output. On success [onCloned] receives the new project.
 */
@Composable
fun GitCloneDialog(
    onCloned: (ProjectItem) -> Unit,
    onDismiss: () -> Unit,
    initialUrl: String = "",
    onInstallRuntime: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val projectNameFocusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var repoUrl by remember { mutableStateOf(initialUrl) }
    // Signed in to GitHub (Settings → GitHub): private repositories clone too, and can be picked from a list
    val github by ai.antigem.data.github.GitHubManager.state.collectAsState()
    val githubSignedIn = github.signedIn
    var showRepoPicker by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        ai.antigem.data.github.GitHubManager.init(context)
        ai.antigem.data.github.GitHubManager.refreshIfStale()
    }
    var projectName by remember { mutableStateOf("") }
    var started by remember { mutableStateOf(false) }
    val logs = remember { mutableStateListOf<String>() }
    var isRunning by remember { mutableStateOf(false) }
    var exitCode by remember { mutableStateOf<Int?>(null) }
    var runtimeUnavailable by remember { mutableStateOf(false) }
    var durationMs by remember { mutableStateOf(0L) }
    var cloneProgress by remember { mutableStateOf<GitCloneProgress?>(null) }
    var executionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val listState = rememberLazyListState()

    val trimmedUrl = repoUrl.trim()
    val urlValid = trimmedUrl.startsWith("https://") && repoNameOf(trimmedUrl).isNotBlank()
    val nameValid = projectName.isBlank() || projectName.trim().matches(Regex("[A-Za-z0-9._-]+"))

    val activity = (context as? android.app.Activity) ?: ((context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity)
    DisposableEffect(isRunning) {
        val window = activity?.window
        if (isRunning) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun startClone() {
        executionJob?.cancel()
        started = true
        executionJob = scope.launch {
            isRunning = true
            exitCode = null
            runtimeUnavailable = false
            cloneProgress = null
            logs.clear()
            logs.add(context.getString(R.string.workspace_guidance_clone_initializing))
            var clonedPath: String? = null
            val startedAt = System.currentTimeMillis()
            val runClone: suspend ((String) -> Unit) -> Pair<Int, Long> = { sink ->
                if (ai.antigem.data.local.LocalGitClone.available(context)) {
                    val r = ai.antigem.data.local.LocalGitClone.run(context, trimmedUrl, projectName.trim()) { line ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { sink(line) }
                    }
                    r.exitCode to r.durationMs
                } else if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
                    val code = ai.antigem.data.remote.AgyBridgeService.instance
                        .cloneRepository(trimmedUrl, projectName.trim(), onLine = sink)
                    code to (System.currentTimeMillis() - startedAt)
                } else {
                    runtimeUnavailable = true
                    sink(context.getString(R.string.workspace_guidance_clone_runtime_unavailable))
                    1 to (System.currentTimeMillis() - startedAt)
                }
            }
            val (resultExit, resultDuration) = runClone { line ->
                if (line.startsWith(CLONED_PATH_MARKER)) {
                    clonedPath = line.removePrefix(CLONED_PATH_MARKER).trim()
                    return@runClone
                }
                if (line.isBlank() || line.startsWith("ANTIGEM_EXIT=")) return@runClone
                parseGitCloneProgress(line)?.let { cloneProgress = it }
                // git redraws its progress ("Receiving objects:  45% (450/1000)"): keep one line per phase
                val phase = line.substringBefore(':', "")
                val prevPhase = logs.lastOrNull()?.substringBefore(':', "")
                if (line.contains('%') && phase.isNotEmpty() && phase == prevPhase) {
                    logs[logs.size - 1] = line
                } else {
                    logs.add(line)
                }
            }
            exitCode = resultExit
            durationMs = resultDuration
            isRunning = false
            cloneProgress = null
            val path = clonedPath
            if (resultExit == 0 && path != null) {
                delay(800) // let the success line be seen before the chat comes back
                onCloned(ProjectItem(File(path).name, path))
            }
        }
    }

    LaunchedEffect(logs.size, logs.lastOrNull()) {
        if (logs.isNotEmpty()) listState.scrollToItem(logs.size - 1)
    }

    val pane = when {
        started -> GitClonePane.Output
        showRepoPicker && githubSignedIn -> GitClonePane.RepositoryPicker
        else -> GitClonePane.Form
    }
    DsBottomSheet(
        onDismiss = { if (!isRunning) onDismiss() },
        skipPartiallyExpanded = true,
        imePadding = true,
        dismissible = !isRunning
    ) {
        val sheetFocusManager = LocalFocusManager.current
        val closeRepositoryPicker: () -> Unit = {
            sheetFocusManager.clearFocus()
            showRepoPicker = false
        }
        BackHandler(enabled = pane == GitClonePane.RepositoryPicker, onBack = closeRepositoryPicker)
        Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsSheetHeightCap(0.85f)
                    .padding(horizontal = AgclioDesign.spacing.lg)
                    .padding(bottom = AgclioDesign.spacing.lg)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    when {
                        !started -> Icon(DsRoundedIcons.Download, contentDescription = null,
                            tint = DsRoundedIcons.foreground(), modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        isRunning -> Icon(DsRoundedIcons.Terminal, contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        exitCode == 0 -> Icon(DsRoundedIcons.Success, contentDescription = null,
                            tint = AppColors.success, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                        else -> Icon(DsRoundedIcons.Error, contentDescription = null,
                            tint = AppColors.danger, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.git_clone_dialog_clone_git_repository),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = when {
                                !started -> if (githubSignedIn) stringResource(R.string.git_clone_dialog_public_and_your_github_repositories_cloned_into)
                                    else stringResource(R.string.git_clone_dialog_public_repositories_only_cloned_into_your_home)
                                isRunning -> stringResource(R.string.git_clone_dialog_cloning)
                                exitCode == 0 -> stringResource(R.string.git_clone_dialog_cloned_in_s_opening_project, ((durationMs / 1000.0)).toString())
                                else -> stringResource(R.string.git_clone_dialog_clone_failed_exit, exitCode.toString())
                            },
                            style = AgclioDesign.typography.rowSubtitle,
                            color = when {
                                !started -> MaterialTheme.colorScheme.onSurfaceVariant
                                isRunning -> MaterialTheme.colorScheme.onSurfaceVariant
                                exitCode == 0 -> AppColors.success
                                else -> AppColors.danger
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))

                DsMorphingContent(
                    targetState = pane,
                    direction = { from, to -> to.ordinal.compareTo(from.ordinal) },
                    modifier = Modifier.fillMaxWidth(),
                    label = "git_clone_body"
                ) { currentPane ->
                if (currentPane == GitClonePane.RepositoryPicker) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        DsSheetHeader(
                            title = stringResource(R.string.git_clone_dialog_choose_from_my_github_repositories),
                            leading = {
                                DsIconButton(
                                    icon = DsRoundedIcons.Back,
                                    label = stringResource(R.string.agent_approval_panel_back),
                                    onClick = closeRepositoryPicker
                                )
                            }
                        )
                        GitHubRepoPicker(github) { url ->
                            repoUrl = url
                            closeRepositoryPicker()
                        }
                    }
                } else if (currentPane == GitClonePane.Form) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                    DsTextField(
                        value = repoUrl,
                        onValueChange = { repoUrl = it },
                        label = stringResource(R.string.git_clone_dialog_repository_url),
                        placeholder = "https://github.com/owner/repo",
                        singleLine = true,
                        isError = trimmedUrl.isNotEmpty() && !urlValid,
                        supportingText = if (trimmedUrl.isNotEmpty() && !urlValid) {
                            if (githubSignedIn) stringResource(R.string.git_clone_dialog_paste_an_https_repository_url)
                            else stringResource(R.string.git_clone_dialog_paste_a_public_https_repository_url)
                        } else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(
                            onNext = { projectNameFocusRequester.requestFocus() }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (githubSignedIn) {
                        DsButton(
                            text = stringResource(R.string.git_clone_dialog_choose_from_my_github_repositories),
                            onClick = {
                                if (!showRepoPicker) {
                                    sheetFocusManager.clearFocus()
                                    showRepoPicker = true
                                    if (!github.reposLoaded) ai.antigem.data.github.GitHubManager.loadRepos()
                                }
                            },
                            kind = DsButtonKind.TEXT,
                            minHeight = AgclioDesign.sizes.touchTarget
                        )
                    }
                    Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
                    DsTextField(
                        value = projectName,
                        onValueChange = { projectName = it },
                        label = stringResource(R.string.git_clone_dialog_project_name_optional),
                        placeholder = repoNameOf(trimmedUrl).ifBlank { stringResource(R.string.git_clone_dialog_same_as_repository) },
                        singleLine = true,
                        isError = !nameValid,
                        supportingText = if (!nameValid) stringResource(R.string.git_clone_dialog_use_letters_numbers_or)
                            else "~/${projectName.trim().ifBlank { repoNameOf(trimmedUrl).ifBlank { "<repo>" } }}",
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                focusManager.clearFocus()
                                if (urlValid && nameValid) startClone()
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(projectNameFocusRequester)
                    )
                    Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))
                    DsButton(
                        text = stringResource(R.string.git_clone_dialog_clone),
                        onClick = { startClone() },
                        enabled = urlValid && nameValid,
                        leadingIcon = DsRoundedIcons.Download,
                        modifier = Modifier.fillMaxWidth()
                    )
                    }
                } else {
                    Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.70f)) {
                    if (isRunning) {
                        val progress = cloneProgress
                        if (progress != null) {
                            DsProgress(
                                progress = progress.fraction,
                                label = progress.label,
                                showPercent = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                DsActivityIndicator(
                                    diameter = 18.dp,
                                    delayMillis = 0,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = logs.lastOrNull()?.replace(GIT_ANSI_REGEX, "")?.trim()
                                        ?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.git_clone_dialog_cloning),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
                    }
                    // Terminal output container
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(ai.antigem.theme.AppColors.terminalBg)
                            .border(AgclioDesign.borders.hairline, AppColors.editorBorder, RoundedCornerShape(AgclioDesign.radii.sm))
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(AgclioDesign.spacing.md)
                        ) {
                            items(logs) { line ->
                                val cleanLine = line.replace(Regex("\u001B\\[[;\\d]*m"), "")
                                val lineColor = when {
                                    cleanLine.startsWith("\u274C") || cleanLine.startsWith("fatal:") || cleanLine.startsWith("error:") -> ai.antigem.theme.AppColors.danger
                                    cleanLine.startsWith("\u2705") -> ai.antigem.theme.AppColors.success
                                    cleanLine.startsWith("\u26A0\uFE0F") || cleanLine.startsWith("warning:") -> ai.antigem.theme.AppColors.warning
                                    cleanLine.startsWith("=") || cleanLine.startsWith("[") -> ai.antigem.theme.AppColors.info
                                    else -> AppColors.terminalFg
                                }
                                Text(
                                    text = cleanLine,
                                    style = AgclioDesign.typography.codeBlock,
                                    color = lineColor
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(AgclioDesign.spacing.md))

                    if (isRunning) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            DsButton(
                                text = stringResource(R.string.chat_input_bar_stop),
                                onClick = {
                                    executionJob?.cancel()
                                    isRunning = false
                                    cloneProgress = null
                                    exitCode = 130
                                    logs.add(context.getString(R.string.workspace_guidance_clone_cancelled))
                                },
                                kind = DsButtonKind.DANGER,
                                leadingIcon = DsRoundedIcons.Stop
                            )
                        }
                    } else if (exitCode != 0) {
                        val failureKind = classifyCloneFailure(logs, runtimeUnavailable)
                        if (failureKind != null) {
                            val hintText = when (failureKind) {
                                GitCloneFailureKind.RUNTIME_UNAVAILABLE -> stringResource(R.string.workspace_guidance_clone_cause_runtime)
                                GitCloneFailureKind.AUTH -> stringResource(R.string.workspace_guidance_clone_cause_auth)
                                GitCloneFailureKind.ALREADY_EXISTS -> stringResource(R.string.workspace_guidance_clone_cause_exists)
                                GitCloneFailureKind.NETWORK -> stringResource(R.string.workspace_guidance_clone_cause_network)
                            }
                            DsHintBanner(
                                text = hintText,
                                tone = DsStatusTone.WARNING,
                                actionLabel = if (failureKind == GitCloneFailureKind.RUNTIME_UNAVAILABLE && onInstallRuntime != null) {
                                    stringResource(R.string.workspace_guidance_install_linux_runtime)
                                } else null,
                                onAction = if (failureKind == GitCloneFailureKind.RUNTIME_UNAVAILABLE) onInstallRuntime else null,
                            )
                            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
                        }
                        DsActionPair(
                            secondaryLabel = stringResource(R.string.agent_approval_panel_back),
                            primaryLabel = stringResource(R.string.accounts_ui_close),
                            onSecondary = { started = false },
                            onPrimary = onDismiss
                        )
                    }
                    }
                }
                }
            }
    }
}

/** The signed-in GitHub account's repositories (Settings → GitHub), searchable; picking one gives its clone URL. */
@Composable
private fun GitHubRepoPicker(github: ai.antigem.data.github.GitHubManager.State, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var errorDetailsExpanded by remember(github.reposError) { mutableStateOf(false) }
    val q = query.trim()
    val matches = remember(github.repos, q) {
        github.repos.filter { q.isEmpty() || it.fullName.contains(q, true) || it.description?.contains(q, true) == true }.take(100)
    }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.git_clone_dialog_search_repositories),
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )
        when {
            github.reposLoading && github.repos.isEmpty() ->
                DsLoadingRow(label = stringResource(R.string.git_clone_dialog_loading_your_repositories))
            github.reposError != null && github.repos.isEmpty() -> {
                val rawError = github.reposError.orEmpty()
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                    DsHintBanner(
                        text = stringResource(R.string.workspace_guidance_clone_repos_load_failed),
                        tone = DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.workspace_guidance_retry),
                        onAction = { ai.antigem.data.github.GitHubManager.loadRepos() },
                    )
                    if (rawError.isNotBlank()) {
                        DsDisclosureHeader(
                            title = stringResource(R.string.workspace_guidance_view_diagnostics),
                            expanded = errorDetailsExpanded,
                            onToggle = { errorDetailsExpanded = !errorDetailsExpanded },
                            compact = true,
                        )
                        DsExpandableContent(expanded = errorDetailsExpanded) {
                            Text(
                                text = rawError,
                                style = AgclioDesign.typography.codeBlock,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
            matches.isEmpty() -> Text(if (q.isEmpty()) stringResource(R.string.git_clone_dialog_no_repositories) else stringResource(R.string.git_clone_dialog_no_repository_matches, q.toString()), style = AgclioDesign.typography.rowSubtitle)
        }
        if (matches.isNotEmpty()) {
            DsInsetBlock(
                radius = AgclioDesign.radii.sm,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .border(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(AgclioDesign.radii.sm))
            ) {
                LazyColumn {
                    items(matches, key = { it.fullName }) { repo ->
                        DsObjectRow(
                            title = repo.fullName,
                            subtitle = repo.description,
                            onClick = { onPick(repo.cloneUrl) },
                            trailing = if (repo.isPrivate) {
                                {
                                    DsStatusPill(
                                        label = stringResource(R.string.agy_cloud_ui_private),
                                        tone = DsStatusTone.WARNING
                                    )
                                }
                            } else null
                        )
                    }
                }
            }
        }
    }
}
