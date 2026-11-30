package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.openai.SiwcDirectChat
import ai.antigem.data.agent.openai.SiwcWorkArtifact
import ai.antigem.data.agent.openai.SiwcWorkProject
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource

@Composable
internal fun SiwcWorkProjectsPage(chat: SiwcDirectChat, onDismiss: () -> Unit, onStarted: () -> Unit) {
    val projects by chat.projects.collectAsState()
    val activeId by chat.projectId.collectAsState()
    val busy by chat.historyBusy.collectAsState()
    val streaming by chat.streaming.collectAsState()
    val loading by chat.loading.collectAsState()
    val error by chat.historyError.collectAsState()
    val available by chat.projectsAvailable.collectAsState()
    val enabled = !busy && !streaming && !loading
    var editing by remember { mutableStateOf(false) }
    var editId by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var instructions by remember { mutableStateOf("") }
    var starting by remember { mutableStateOf(false) }
    var startId by remember { mutableStateOf<String?>(null) }
    var delete by remember { mutableStateOf<SiwcWorkProject?>(null) }
    var preview by remember { mutableStateOf<Pair<String, SiwcWorkArtifact>?>(null) }
    var removing by remember { mutableStateOf<Pair<String, SiwcWorkArtifact>?>(null) }

    fun edit(project: SiwcWorkProject?) {
        editId = project?.id; name = project?.name.orEmpty(); instructions = project?.instructions.orEmpty()
        editing = true
    }
    fun start(id: String?) { startId = id; starting = true }

    SettingsSubPage(title = stringResource(R.string.siwc_projects), onBack = onDismiss) {
        DsHintBanner(text = stringResource(R.string.siwc_project_scope))
        if (!available) DsHintBanner(text = stringResource(R.string.siwc_project_unavailable), tone = DsStatusTone.DANGER)
        if (busy) DsLoadingRow(label = stringResource(R.string.shared_tools_working))
        error?.let { DsHintBanner(text = stringResource(R.string.siwc_error, it), tone = DsStatusTone.DANGER) }
        DsSettingsGroup(2) { index ->
            if (index == 0) DsSettingsRow(title = stringResource(R.string.siwc_project_create),
                enabled = available && enabled && projects.size < 16, showChevron = true, onClick = { edit(null) })
            else DsSettingsRow(title = stringResource(R.string.siwc_project_none), enabled = enabled,
                showChevron = true, onClick = { start(null) })
        }
        projects.forEach { project ->
            DsGroupedCard {
                DsSettingsRow(title = project.name,
                    subtitle = stringResource(R.string.siwc_project_source_count, project.sources.size),
                    trailingText = if (activeId == project.id) stringResource(R.string.siwc_selected) else null)
                DsSettingsRow(title = stringResource(R.string.siwc_project_new_chat), enabled = enabled,
                    showChevron = true, onClick = { start(project.id) })
                DsSettingsRow(title = stringResource(R.string.siwc_project_edit), enabled = enabled,
                    showChevron = true, onClick = { edit(project) })
                project.sources.forEach { source ->
                    DsSettingsRow(title = source.name, subtitle = ai.antigem.data.files.FileKinds.formatSize(source.byteSize.toLong()),
                        icon = DsRoundedIcons.File, showChevron = true, onClick = { preview = project.id to source })
                }
                DsSettingsRow(title = stringResource(R.string.siwc_project_delete), destructive = true,
                    enabled = enabled && activeId != project.id, onClick = { delete = project })
            }
        }
    }
    if (editing) SettingsSubPage(title = stringResource(if (editId == null) R.string.siwc_project_create else R.string.siwc_project_edit),
        onBack = { editing = false }) {
        DsTextField(value = name, onValueChange = { if (it.length <= 80) name = it },
            label = stringResource(R.string.siwc_project_name))
        DsTextField(value = instructions, onValueChange = { if (it.length <= 12_000) instructions = it },
            label = stringResource(R.string.siwc_project_instructions), singleLine = false, minLines = 4, maxLines = 12)
        DsButton(text = stringResource(R.string.siwc_work_instructions_save), enabled = enabled && name.isNotBlank(),
            onClick = { chat.saveProject(editId, name, instructions); editing = false })
    }
    if (starting) DsConfirmDialog(title = stringResource(R.string.siwc_project_new_chat),
        message = stringResource(R.string.siwc_project_start_confirm),
        confirmLabel = stringResource(R.string.siwc_direct_new), dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { starting = false; if (enabled) { chat.startProjectChat(startId); onStarted() } },
        onDismiss = { starting = false })
    delete?.let { project ->
        DsConfirmDialog(title = stringResource(R.string.siwc_project_delete),
            message = stringResource(R.string.siwc_project_delete_hint),
            confirmLabel = stringResource(R.string.siwc_project_delete), dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true, onConfirm = { chat.deleteProject(project.id); delete = null }, onDismiss = { delete = null })
    }
    preview?.let { item ->
        SettingsSubPage(title = item.second.name, onBack = { preview = null }) {
            DsButton(text = stringResource(R.string.siwc_project_remove_source), kind = DsButtonKind.TEXT,
                enabled = enabled, onClick = { removing = item })
            SelectionContainer {
                if (item.second.mimeType == "text/markdown") MarkdownContent(content = item.second.content)
                else Text(item.second.content)
            }
        }
    }
    removing?.let { item ->
        DsConfirmDialog(title = stringResource(R.string.siwc_project_remove_source),
            message = stringResource(R.string.siwc_project_remove_hint),
            confirmLabel = stringResource(R.string.siwc_project_remove_source), dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true, onConfirm = { chat.removeProjectSource(item.first, item.second.id); removing = null; preview = null },
            onDismiss = { removing = null })
    }
}
