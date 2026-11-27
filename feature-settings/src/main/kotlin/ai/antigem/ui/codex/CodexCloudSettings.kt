package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.*
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsSubPage
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class CloudReview(val task: CodexCloudTask, val attempt: Int, val result: CodexCloudResult)

@Composable
internal fun CodexCloudSettings(backend: CodexChatBackend) {
    val context = LocalContext.current
    val cloud = remember(context, backend) { CodexCloud(context, backend.client) }
    val enabled by cloud.enabled.collectAsState()
    val activeProject by IdeDaemonManager.activeProject.collectAsState()
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current
    var tasks by remember { mutableStateOf<List<CodexCloudTask>>(emptyList()) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var editor by remember { mutableStateOf(false) }
    var environment by remember { mutableStateOf("") }
    var branch by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var submitWorkspace by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<CodexCloudTask?>(null) }
    var attempt by remember { mutableIntStateOf(1) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var receipt by remember { mutableStateOf<String?>(null) }
    var review by remember { mutableStateOf<CloudReview?>(null) }
    var applyWorkspace by remember { mutableStateOf("") }
    var confirmApply by remember { mutableStateOf(false) }

    suspend fun refresh(append: Boolean = false) {
        val result = cloud.tasks(if (append) cursor else null)
        tasks = ((if (append) tasks else emptyList()) + result.tasks).distinctBy { it.id }
        cursor = result.cursor
        loaded = true
    }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failure = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { failure = error.message?.take(2000) ?: "Codex Cloud unavailable" }
            finally { busy = false }
        }
    }
    fun web(url: String = CodexCloud.WEB_URL) {
        try {
            val parsed = android.net.Uri.parse(url)
            require(parsed.scheme == "https" && parsed.host == "chatgpt.com" && parsed.userInfo == null && parsed.port == -1)
            browser.openUri(url)
        } catch (_: Exception) { failure = "Browser unavailable" }
    }
    val workspace = activeProject?.path.orEmpty().removePrefix("file://")
    LaunchedEffect(enabled) {
        if (enabled && !loaded && !busy) run { refresh() }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.codex_cloud_title), icon = DsRoundedIcons.Cloud,
                trailing = { DsSwitch(enabled, { next ->
                    cloud.setEnabled(next)
                    if (!next) {
                        tasks = emptyList(); cursor = null; loaded = false; selected = null; review = null; receipt = null
                    }
                }, enabled = !busy) })
        }
        DsSettingsGroup(if (enabled) 3 else 1) { index ->
            if (!enabled || index == 0) DsSettingsRow(title = stringResource(R.string.codex_cloud_web),
                showChevron = true, onClick = { web() })
            else if (index == 1) DsSettingsRow(title = stringResource(R.string.codex_cloud_new),
                icon = DsRoundedIcons.Add, enabled = !busy, onClick = {
                    submitWorkspace = workspace
                    prompt = ""; branch = ""; editor = true
                })
            else DsSettingsRow(title = stringResource(R.string.codex_cloud_refresh), icon = DsRoundedIcons.Refresh,
                enabled = !busy, onClick = { run { refresh() } })
        }
        if (busy) DsLoadingRow(stringResource(R.string.shared_mcp_loading))
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (enabled) {
            DsHintBanner(text = stringResource(R.string.codex_cloud_scope))
            receipt?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
            if (loaded && tasks.isEmpty()) DsHintBanner(text = stringResource(R.string.codex_cloud_empty))
            if (tasks.isNotEmpty()) DsSettingsGroup(tasks.size) { i ->
                val task = tasks[i]
                DsSettingsRow(title = task.title?.takeIf { it.isNotBlank() } ?: task.id,
                    subtitle = listOfNotNull(task.environmentLabel, task.status).joinToString(" · "),
                    showChevron = true, onClick = {
                        selected = task; attempt = 1; statusText = null; review = null
                    })
            }
            if (cursor != null) DsButton(text = stringResource(R.string.codex_cloud_more), enabled = !busy,
                kind = DsButtonKind.TEXT, onClick = { run { refresh(true) } })
        }
    }
    if (editor) {
        SettingsSubPage(title = stringResource(R.string.codex_cloud_new), onBack = { if (!busy) editor = false },
            onSave = {
                run {
                    val result = cloud.submit(environment, branch, prompt, submitWorkspace)
                    receipt = result.output
                    editor = false
                    prompt = ""
                    refresh()
                }
            }, canSave = !busy && environment.isNotBlank() && prompt.isNotBlank() && (branch.isNotBlank() || submitWorkspace.isNotBlank())) {
            DsTextField(value = environment, onValueChange = { environment = it }, label = stringResource(R.string.codex_cloud_environment), enabled = !busy)
            val previous = tasks.filter { !it.environmentId.isNullOrBlank() }.distinctBy { it.environmentId }
            if (previous.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.codex_cloud_recent_env))
                DsSettingsGroup(previous.size) { i ->
                    val task = previous[i]
                    DsSettingsRow(title = task.environmentLabel ?: task.environmentId.orEmpty(),
                        trailingText = task.environmentId, enabled = !busy,
                        onClick = { environment = task.environmentId.orEmpty() })
                }
            }
            DsTextField(value = branch, onValueChange = { branch = it }, label = stringResource(R.string.codex_cloud_branch), enabled = !busy)
            DsTextField(value = submitWorkspace, onValueChange = { submitWorkspace = it }, label = stringResource(R.string.codex_cloud_workspace), enabled = !busy)
            DsTextField(value = prompt, onValueChange = { prompt = it }, label = stringResource(R.string.codex_cloud_prompt),
                singleLine = false, minLines = 4, enabled = !busy)
            DsHintBanner(text = stringResource(R.string.codex_cloud_submit_scope))
            if (busy) DsLoadingRow(stringResource(R.string.shared_mcp_loading))
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        }
    }
    selected?.let { task ->
        SettingsSubPage(title = task.title ?: task.id, onBack = { if (!busy) { selected = null; review = null } }) {
            DsSettingsGroup(3) { index ->
                when (index) {
                    0 -> DsSettingsRow(title = stringResource(R.string.codex_cloud_status), enabled = !busy, onClick = {
                        run { statusText = cloud.status(task).output }
                    })
                    1 -> DsSettingsRow(title = stringResource(R.string.codex_cloud_diff), enabled = !busy, onClick = {
                        run {
                            review = null
                            val result = cloud.diff(task, attempt)
                            review = CloudReview(task, attempt, result)
                            applyWorkspace = workspace
                        }
                    })
                    else -> DsSettingsRow(title = stringResource(R.string.codex_cloud_web), showChevron = true,
                        onClick = { web(task.url ?: CodexCloud.WEB_URL) })
                }
            }
            val total = (task.attemptTotal ?: 1).coerceIn(1,4)
            if (total > 1) DsSettingsGroup(total) { index ->
                DsSettingsRow(title = stringResource(R.string.codex_cloud_attempt, index + 1),
                    trailing = { DsRadioButton(selected = attempt == index + 1, onClick = {
                        attempt = index + 1; review = null
                    }, enabled = !busy) })
            }
            if (busy) DsLoadingRow(stringResource(R.string.shared_mcp_loading))
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            statusText?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
            review?.let { item ->
                DsSectionHeader(stringResource(R.string.codex_cloud_diff))
                val fullReview = item.result.output.length <= 200_000
                SelectionContainer { Text(item.result.output.take(200_000), style = MaterialTheme.typography.bodySmall) }
                if (!fullReview) DsHintBanner(text = stringResource(R.string.codex_cloud_diff_too_large))
                DsTextField(value = applyWorkspace, onValueChange = { applyWorkspace = it },
                    label = stringResource(R.string.codex_cloud_workspace), enabled = !busy)
                DsButton(text = stringResource(R.string.codex_cloud_apply), enabled = !busy &&
                    fullReview && item.result.digest != null && item.result.output.isNotBlank() && applyWorkspace.startsWith("/"),
                    onClick = { confirmApply = true }, kind = DsButtonKind.PRIMARY)
            }
        }
    }
    val reviewed = review
    if (confirmApply && reviewed != null) DsConfirmDialog(title = stringResource(R.string.codex_cloud_apply),
        message = stringResource(R.string.codex_cloud_apply_scope, applyWorkspace),
        confirmLabel = stringResource(R.string.codex_cloud_apply),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = {
            confirmApply = false
            run {
                cloud.apply(reviewed.task, reviewed.attempt, applyWorkspace, checkNotNull(reviewed.result.digest))
                review = null
                statusText = context.getString(R.string.codex_cloud_applied)
            }
        }, onDismiss = { confirmApply = false })
}
