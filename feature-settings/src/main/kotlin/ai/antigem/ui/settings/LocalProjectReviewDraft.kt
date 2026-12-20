package ai.antigem.ui.settings

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ClipDescription
import android.os.PersistableBundle
import ai.antigem.data.automation.LOCAL_REVIEW
import ai.antigem.data.automation.matchesInspection
import ai.antigem.data.automation.LocalAutomationScheduler
import ai.antigem.data.automation.AutomationEngine
import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.automation.InspectionDraft
import ai.antigem.data.automation.InspectionDraftLoad
import ai.antigem.data.automation.InspectionDraftSave
import ai.antigem.data.automation.InspectionDraftScope
import ai.antigem.data.automation.InspectionDraftStore
import ai.antigem.data.automation.captureInspectionDraftScope
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.ProjectPickerDialog
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

private data class DraftTarget(val project: ProjectItem, val scope: InspectionDraftScope)

/** On-device checks and isolated Codex drafts share one validated project selector. */
@Composable
internal fun LocalProjectReviewEntry(cardBg: Color, codex: CodexChatBackend?) {
    var expanded by remember { mutableStateOf(false) }
    DsSettingsGroup(count = 1, containerColor = cardBg) {
        DsSettingsRow(
            title = stringResource(R.string.local_project_review_title),
            subtitle = stringResource(R.string.local_project_review_subtitle),
            expanded = expanded,
            onClick = { expanded = !expanded }
        )
    }
    DsExpandableContent(expanded = expanded) { LocalProjectReviewDraft(cardBg, codex) }
}

@Composable
private fun LocalProjectReviewDraft(cardBg: Color, codex: CodexChatBackend?) {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { AuthPreferences.getInstance(context) }
    val remoteFlow = remember(prefs) { prefs.observeRemoteMode() }
    val runtimeFlow = remember(prefs) { prefs.observeEnvironmentType() }
    val remote by remoteFlow.collectAsState(AuthPreferences.currentRemoteMode)
    val runtime by runtimeFlow.collectAsState(prefs.getEnvironmentTypeSync())
    val projects by IdeDaemonManager.projects.collectAsState()
    val model = codex?.selectedModelId?.collectAsState()?.value.orEmpty()
    val effort = codex?.effort?.collectAsState()?.value.orEmpty()
    val mode = codex?.permissionMode?.collectAsState()?.value.orEmpty()
    val agentId = codex?.let { codexDraftId(model, effort, mode) }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        if (remote || AuthPreferences.isRemoteEndpoint()) {
            SettingsSectionFooter(stringResource(R.string.local_project_review_local_only))
        } else {
            key(runtime, agentId) {
                ProjectDraftSelection(cardBg, codex, agentId, projects)
            }
        }
    }
}

@Composable
private fun ProjectDraftSelection(
    cardBg: Color,
    codex: CodexChatBackend?,
    codexId: String?,
    projects: List<ProjectItem>
) {
    var agentId by remember { mutableStateOf(LOCAL_REVIEW) }
    val context = LocalContext.current.applicationContext
    var picked by remember { mutableStateOf<String?>(null) }
    val loaded by key(projects, agentId) {
        produceState<Pair<List<DraftTarget>, String?>?>(null) {
            value = withContext(Dispatchers.IO) {
                val targets = projects.mapNotNull { project ->
                    projectDraftTarget(context, codex, agentId, project)
                }.distinctBy { it.scope.projectId }
                val remembered = targets.firstOrNull()?.let { savedProject(context, it.scope) }
                targets to targets.singleOrNull { digest(it.scope.projectId) == remembered }?.scope?.projectId
            }
        }
    }
    val (targets, remembered) = loaded ?: run {
        DsActivityIndicator()
        return
    }
    if (targets.isEmpty()) {
        SettingsSectionFooter(stringResource(R.string.local_project_review_no_projects))
        return
    }

    val projectId = picked ?: remembered
    var picking by remember { mutableStateOf(false) }
    val selected = targets.singleOrNull { it.scope.projectId == projectId }
    val codexLabel = stringResource(R.string.local_project_review_codex_default)

    DsSettingsGroup(count = if (codexId == null) 1 else 2, containerColor = cardBg) { index ->
        if (index == 0) {
            DsSettingsRow(
                title = stringResource(R.string.local_project_review_select_project),
                subtitle = selected?.project?.name,
                showChevron = true,
                onClick = { picking = true }
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.local_project_review_select_agent),
                    style = AgclioDesign.typography.rowTitle
                )
                DsAdaptiveSlidingSelector(
                    options = listOf(
                        DsSegmentOption(LOCAL_REVIEW, stringResource(R.string.local_project_review_builtin)),
                        DsSegmentOption(checkNotNull(codexId), codexLabel)
                    ),
                    selected = agentId,
                    onSelect = { agentId = it },
                    style = DsSlidingSelectorStyle.HighContrast,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
    if (picking) {
        ProjectPickerDialog(
            projects = targets.map(DraftTarget::project),
            activeProject = selected?.project,
            onSelectProject = { project ->
                targets.singleOrNull { it.project.path == project?.path }?.let {
                    picked = it.scope.projectId
                    true
                } ?: false
            },
            onBrowseFolder = {},
            editable = false,
            allowNoWorkspace = false,
            showBoundHint = false,
            onDismiss = { picking = false }
        )
    }
    if (agentId == LOCAL_REVIEW) {
        if (selected != null) key(selected.scope) { InspectionActions(cardBg, selected) }
        SettingsSectionFooter(stringResource(R.string.local_project_review_data_boundary))
    } else {
        if (selected != null && codex != null) {
            key(selected.scope) { ProjectReviewEditor(cardBg, codex, selected) }
        }
        SettingsSectionFooter(stringResource(R.string.local_project_review_blocked))
    }
}

@Composable
private fun InspectionActions(cardBg: Color, target: DraftTarget) {
    val context = LocalContext.current.applicationContext
    val coroutine = rememberCoroutineScope()
    val tasks by LocalAutomationScheduler.tasks.collectAsState()
    val task = tasks.singleOrNull { it.matchesInspection(target.scope) }
    val busy = task != null && (task.activeRun.isNotEmpty() || task.manualPending)
    var minutes by remember(task?.revision) { mutableStateOf(if (task?.enabled == true) task.intervalMinutes else 0) }
    var invalid by remember { mutableStateOf(false) }
    DsSettingsGroup(count = 2, containerColor = cardBg) { index ->
        if (index == 0) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.local_project_review_frequency),
                    style = AgclioDesign.typography.rowTitle
                )
                DsAdaptiveSlidingSelector(
                    options = listOf(
                        DsSegmentOption(0, stringResource(R.string.local_automations_run_now)),
                        DsSegmentOption(60, stringResource(R.string.local_project_review_hourly)),
                        DsSegmentOption(360, stringResource(R.string.local_project_review_six_hours)),
                        DsSegmentOption(1440, stringResource(R.string.local_project_review_day))
                    ),
                    selected = minutes,
                    onSelect = { minutes = it },
                    style = DsSlidingSelectorStyle.HighContrast,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        } else {
            val action = when {
                busy -> R.string.local_automations_stop
                minutes == 0 -> R.string.local_automations_run_now
                else -> R.string.local_project_review_schedule
            }
            DsSettingsRow(
                title = stringResource(action),
                subtitle = if (task != null) stringResource(R.string.local_project_review_manage) else null,
                onClick = {
                    if (busy) LocalAutomationScheduler.stop(context, task.id)
                    else {
                        val interval = minutes
                        coroutine.launch {
                            invalid = !withContext(Dispatchers.IO) {
                                if (projectDraftTarget(context, null, LOCAL_REVIEW, target.project) != target) false
                                else {
                                    rememberProject(context, target.scope)
                                    LocalAutomationScheduler.requestInspection(context, target.scope, target.project.name, interval)
                                    true
                                }
                            }
                        }
                    }
                }
            )
        }
    }
    if (invalid) SettingsSectionFooter(stringResource(R.string.local_project_review_reselect))
}

@Composable
private fun ProjectReviewEditor(cardBg: Color, codex: CodexChatBackend, target: DraftTarget) {
    val context = LocalContext.current.applicationContext
    val coroutine = rememberCoroutineScope()
    val loaded by produceState<InspectionDraftLoad?>(null, target.scope) {
        value = withContext(Dispatchers.IO) {
            if (projectDraftTarget(context, codex, target.scope.agentId, target.project) != target) {
                InspectionDraftLoad.Unavailable
            } else runCatching { draftStore(context).load(target.scope) }.getOrDefault(InspectionDraftLoad.Unavailable)
        }
    }
    val initial = when (val result = loaded) {
        null -> {
            DsActivityIndicator()
            return
        }
        InspectionDraftLoad.Unavailable -> {
            DsHintBanner(text = stringResource(R.string.local_project_review_save_failed), tone = DsStatusTone.WARNING)
            return
        }
        InspectionDraftLoad.Missing -> stringResource(R.string.local_project_review_default_task)
        is InspectionDraftLoad.Stored -> result.draft.prompt
    }
    var edited by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<Boolean?>(null) }
    val text = edited ?: initial
    val draft = remember(text) { runCatching { InspectionDraft(text) }.getOrNull() }
    SettingsContentCard(containerColor = cardBg) {
        DsTextField(
            value = text,
            onValueChange = { edited = it.take(1_024); saved = null; copied = false },
            label = stringResource(R.string.local_project_review_task),
            modifier = Modifier.fillMaxWidth(),
            enabled = !saving,
            singleLine = false,
            minLines = 2,
            maxLines = 5
        )
        DsButton(
            text = stringResource(R.string.local_project_review_save),
            kind = DsButtonKind.SECONDARY,
            enabled = !saving && draft != null,
            loading = saving,
            onClick = {
                if (!saving && draft != null) {
                    saving = true
                    coroutine.launch {
                        try {
                            saved = withContext(Dispatchers.IO) {
                                val fresh = projectDraftTarget(context, codex, target.scope.agentId, target.project)
                                if (fresh != target) return@withContext false
                                runCatching {
                                    draftStore(context).save(target.scope, draft) == InspectionDraftSave.SAVED &&
                                        rememberProject(context, target.scope)
                                }.getOrDefault(false)
                            }
                        } finally {
                            saving = false
                        }
                    }
                }
            }
        )
    }
    val tasks by LocalAutomationScheduler.tasks.collectAsState()
    val runs by LocalAutomationScheduler.runs.collectAsState()
    val inspection = tasks.singleOrNull { it.matchesInspection(target.scope.copy(agentId = LOCAL_REVIEW)) }
    val report = runs.firstOrNull { it.taskId == inspection?.id && it.engine == AutomationEngine.INSPECTION }
    if (draft != null && report != null && report.summary.isNotBlank()) {
        DsSettingsGroup(count = 1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.local_project_review_copy),
                subtitle = report.summary,
                onClick = {
                    coroutine.launch {
                        val valid = withContext(Dispatchers.IO) {
                            projectDraftTarget(context, codex, target.scope.agentId, target.project) == target
                        }
                        if (valid && report in LocalAutomationScheduler.runs.value) {
                            val clip = ClipData.newPlainText("Agclio", draft.prompt + "\n\n" + report.summary)
                            clip.description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                            copied = runCatching {
                                checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                            }.isSuccess
                            saved = if (copied) null else false
                        } else saved = false
                    }
                }
            )
        }
    }
    if (copied) SettingsSectionFooter(stringResource(R.string.local_project_review_copied))
    saved?.let {
        val label = if (it) R.string.local_project_review_saved else R.string.local_project_review_save_failed
        DsHintBanner(
            text = stringResource(label),
            tone = if (it) DsStatusTone.SUCCESS else DsStatusTone.WARNING
        )
    }
}

private fun projectDraftTarget(
    context: Context, codex: CodexChatBackend?, agentId: String, project: ProjectItem
): DraftTarget? {
    if (AuthPreferences.isRemoteEndpoint() || IdeDaemonManager.projects.value.none { it.path == project.path } ||
        (agentId != LOCAL_REVIEW && (codex == null ||
            codexDraftId(codex.selectedModelId.value, codex.effort.value, codex.permissionMode.value) != agentId))
    ) return null
    return captureInspectionDraftScope(context, project.path, agentId)?.let { DraftTarget(project, it) }
}

private fun draftStore(context: Context): InspectionDraftStore =
    InspectionDraftStore(File(context.noBackupFilesDir.canonicalFile, "local-project-inspection"))

private fun codexDraftId(model: String, effort: String, mode: String): String =
    "codex:" + digest(listOf(model, effort, mode).joinToString("\u0000"))

private fun selectionKey(scope: InspectionDraftScope): String =
    digest(listOf(scope.profileId, scope.runtimeIdentity, scope.agentId).joinToString("\u0000"))

// Recover only an opaque key, resolved through the freshly validated registered options.
private fun savedProject(context: Context, scope: InspectionDraftScope): String? = runCatching {
    context.getSharedPreferences("project_review_selection", Context.MODE_PRIVATE)
        .getString(selectionKey(scope), null)
}.getOrNull()

private fun rememberProject(context: Context, scope: InspectionDraftScope): Boolean =
    context.getSharedPreferences("project_review_selection", Context.MODE_PRIVATE)
        .edit().putString(selectionKey(scope), digest(scope.projectId)).commit()

private fun digest(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
