package ai.antigem.ui.codex

import androidx.compose.ui.semantics.Role

import androidx.compose.foundation.selection.selectableGroup

import androidx.compose.foundation.selection.selectable

import androidx.compose.foundation.horizontalScroll


import ai.antigem.theme.AntiGemDesign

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

/** Workspace and Settings share the same CLI-backed Cloud task manager. */
@Composable
fun CodexCloudWorkspaceDialog(
    backend: CodexChatBackend,
    workspacePath: String? = null,
    onDismiss: () -> Unit
) {
    SettingsSubPage(title = stringResource(R.string.codex_cloud_title), onBack = onDismiss,
        scrollContent = false) { CodexCloudSettings(backend, workspacePath) }
}

@Composable
internal fun CodexCloudSettings(backend: CodexChatBackend, workspacePath: String? = null) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val cloud = remember(context, backend) { CodexCloud(context, backend.client) }
    val enabled by cloud.enabled.collectAsState()
    val activeProject by IdeDaemonManager.activeProject.collectAsState()
    val scope = rememberCoroutineScope()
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
    val workspace = (workspacePath ?: activeProject?.path).orEmpty().removePrefix("file://")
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
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.codex_cloud_web), icon = DsRoundedIcons.Cloud,
                enabled = !busy, onClick = { run { uriHandler.openUri(CodexCloud.WEB_URL) } })
        }
        if (enabled) DsSettingsGroup(2) { index ->
            if (index == 0) DsSettingsRow(title = stringResource(R.string.codex_cloud_new),
                icon = DsRoundedIcons.Add, enabled = !busy, onClick = {
                    submitWorkspace = workspace
                    prompt = ""; branch = ""; editor = true
                })
            else DsSettingsRow(title = stringResource(R.string.codex_cloud_refresh), icon = DsRoundedIcons.Refresh,
                enabled = !busy, onClick = { run { refresh() } })
        }
        if (busy) DsLoadingRow(stringResource(R.string.shared_tools_working))
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (enabled) {
            DsHintBanner(text = stringResource(R.string.codex_cloud_scope))
            receipt?.let { CloudOutput(it) }
            if (loaded && tasks.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Cloud, title = stringResource(R.string.codex_cloud_empty))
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
            DsTextField(value = environment, onValueChange = { environment = it }, label = stringResource(R.string.codex_cloud_environment), enabled = !busy, placeholder = "输入云端环境 ID", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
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
            DsTextField(value = branch, onValueChange = { branch = it }, label = stringResource(R.string.codex_cloud_branch), enabled = !busy, placeholder = "例如 main", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            DsTextField(value = submitWorkspace, onValueChange = { submitWorkspace = it }, label = stringResource(R.string.codex_cloud_workspace), enabled = !busy, placeholder = "工作区路径（可选）", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            DsTextField(value = prompt, onValueChange = { prompt = it }, label = stringResource(R.string.codex_cloud_prompt),
                singleLine = false, minLines = 4, enabled = !busy,
                    placeholder = "描述需要云端执行的任务…",
                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            DsHintBanner(text = stringResource(R.string.codex_cloud_submit_scope))
            if (busy) DsLoadingRow(stringResource(R.string.shared_tools_working))
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        }
    }
    selected?.let { task ->
        SettingsSubPage(title = task.title ?: task.id, onBack = { if (!busy) { selected = null; review = null } }) {
            DsSettingsGroup(2) { index ->
                when (index) {
                    0 -> DsSettingsRow(title = stringResource(R.string.codex_cloud_status), icon = DsRoundedIcons.Refresh, enabled = !busy, onClick = {
                        run { statusText = cloud.status(task).output }
                    })
                    else -> DsSettingsRow(title = stringResource(R.string.codex_cloud_diff), icon = DsRoundedIcons.Code, enabled = !busy, onClick = {
                        run {
                            review = null
                            val result = cloud.diff(task, attempt)
                            review = CloudReview(task, attempt, result)
                            applyWorkspace = workspace
                        }
                    })
                }
            }
            val total = (task.attemptTotal ?: 1).coerceIn(1,4)
            if (total > 1) DsSettingsGroup(total, modifier = Modifier.selectableGroup()) { index ->
                val isSelected = attempt == index + 1
                DsSettingsRow(title = stringResource(R.string.codex_cloud_attempt, index + 1),
                    enabled = !busy,
                    modifier = Modifier.selectable(isSelected, !busy, Role.RadioButton) {
                        attempt = index + 1; review = null
                    },
                    trailing = { DsRadioButton(selected = isSelected, onClick = null, enabled = !busy) })
            }
            if (busy) DsLoadingRow(stringResource(R.string.shared_tools_working))
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            statusText?.let { CloudOutput(it) }
            review?.let { item ->
                DsSectionHeader(stringResource(R.string.codex_cloud_diff))
                val fullReview = item.result.output.length <= 200_000
                CloudOutput(item.result.output.take(200_000), code = true)
                if (!fullReview) DsHintBanner(text = stringResource(R.string.codex_cloud_diff_too_large))
                DsTextField(value = applyWorkspace, onValueChange = { applyWorkspace = it },
                    label = stringResource(R.string.codex_cloud_workspace), enabled = !busy,
                        placeholder = "应用补丁的目标工作区路径",
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                DsButton(text = stringResource(R.string.codex_cloud_apply), enabled = !busy &&
                    fullReview && item.result.digest != null && item.result.output.isNotBlank() && applyWorkspace.startsWith("/"),
                    onClick = { confirmApply = true }, modifier = Modifier.fillMaxWidth(), kind = DsButtonKind.PRIMARY)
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

/** Keep raw task output selectable and use the shared code typography for reviewed patches. */
@Composable
private fun CloudOutput(output: String, code: Boolean = false) {
    DsGroupedCard {
        SelectionContainer {
            Text(
                output,
                modifier = Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md)
                    .then(if (code) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
                style = if (code) AntiGemDesign.typography.codeBlock else AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
