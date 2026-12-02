package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.openai.SiwcWorkBudget
import ai.antigem.data.agent.openai.SiwcWorkArtifact
import ai.antigem.ui.components.MarkdownContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import android.content.Intent
import android.app.Activity
import ai.antigem.data.agent.openai.SiwcDirectChat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

/** Provider-specific work settings; messages, composer and history live in the main chat. */
@Composable
fun SiwcWorkOptionsPage(chat: SiwcDirectChat, onDismiss: () -> Unit, onProjectStarted: () -> Unit, onAccount: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val streaming by chat.streaming.collectAsState()
    val loading by chat.loading.collectAsState()
    val historyBusy by chat.historyBusy.collectAsState()
    val mcpOptions by chat.mcpOptions.collectAsState()
    val mcpSelected by chat.mcpSelected.collectAsState()
    val budget by chat.budget.collectAsState()
    val webSearch by chat.webSearch.collectAsState()
    val workTools by chat.workTools.collectAsState()
    val workInstructions by chat.workInstructions.collectAsState()
    val artifacts by chat.artifacts.collectAsState()
    val projects by chat.projects.collectAsState()
    val projectId by chat.projectId.collectAsState()
    val activeProject = projects.firstOrNull { it.id == projectId }
    var showMcp by remember { mutableStateOf(false) }
    var showProjects by remember { mutableStateOf(false) }
    var showInstructions by remember { mutableStateOf(false) }
    var instructionsDraft by remember { mutableStateOf("") }
    var showArtifacts by remember { mutableStateOf(false) }
    var previewArtifact by remember { mutableStateOf<SiwcWorkArtifact?>(null) }
    var exporting by remember { mutableStateOf<SiwcWorkArtifact?>(null) }
    var exportingPdf by remember { mutableStateOf(false) }
    var exportWriting by remember { mutableStateOf(false) }
    var exportError by remember { mutableStateOf(false) }
    var exportSaved by remember { mutableStateOf(false) }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val artifact = exporting
        val pdf = exportingPdf
        val uri = result.data?.data
        exporting = null
        exportingPdf = false
        if (result.resultCode == Activity.RESULT_OK && artifact != null && uri != null) {
            exportWriting = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri, "wt") ?: error("output unavailable")
                        output.use { if (pdf) SiwcPdfExport.write(artifact, it) else it.write(artifact.content.encodeToByteArray()) }
                    }
                    exportSaved = true
                    exportError = false
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { exportSaved = false; exportError = true }
                finally { exportWriting = false }
            }
        }
    }
    SettingsSubPage(title = stringResource(R.string.siwc_work_options), onBack = onDismiss) {
        DsSettingsGroup(4) { index ->
            when (index) {
                0 -> DsSettingsRow(title = stringResource(R.string.siwc_title), icon = DsRoundedIcons.Account, showChevron = true, onClick = onAccount)
                1 -> DsSettingsRow(title = "MCP", icon = DsRoundedIcons.Mcp, showChevron = true, enabled = !streaming, onClick = { chat.refreshMcp(); showMcp = true })
                2 -> DsSettingsRow(title = stringResource(R.string.siwc_projects), subtitle = activeProject?.name,
                    icon = DsRoundedIcons.File, showChevron = true, enabled = !streaming && !historyBusy && !loading, onClick = { showProjects = true })
                else -> DsSettingsRow(title = stringResource(R.string.siwc_artifacts), trailingText = artifacts.size.toString(),
                    icon = DsRoundedIcons.File, showChevron = true, onClick = { showArtifacts = true })
            }
        }
        DsHintBanner(text = stringResource(R.string.siwc_work_budget_hint))
        DsSettingsGroup(SiwcWorkBudget.entries.size) { index ->
            val value = SiwcWorkBudget.entries[index]
            DsSettingsRow(title = stringResource(when (value) {
                SiwcWorkBudget.QUICK -> R.string.siwc_budget_quick
                SiwcWorkBudget.WORK -> R.string.siwc_budget_work
                SiwcWorkBudget.EXTENDED -> R.string.siwc_budget_extended
            }), subtitle = stringResource(R.string.siwc_budget_limits, value.rounds, value.calls),
                trailingText = if (budget == value) stringResource(R.string.siwc_selected) else null,
                enabled = !streaming, onClick = { chat.selectBudget(value) })
        }
        DsSettingsGroup(3) { index ->
            if (index == 2) DsSettingsRow(title = stringResource(R.string.siwc_work_instructions),
                subtitle = stringResource(R.string.siwc_work_instructions_hint), showChevron = true,
                enabled = !streaming && !historyBusy, onClick = { instructionsDraft = workInstructions; showInstructions = true })
            else if (index == 0) DsSettingsRow(title = stringResource(R.string.siwc_work_tools), subtitle = stringResource(R.string.siwc_work_tools_hint),
                trailing = { DsSwitch(checked = workTools, enabled = !streaming, onCheckedChange = chat::setWorkTools) })
            else DsSettingsRow(title = stringResource(R.string.siwc_web_search), subtitle = stringResource(R.string.siwc_web_search_hint),
                trailing = { DsSwitch(checked = webSearch, enabled = !streaming, onCheckedChange = chat::setWebSearch) })
        }
    }
    if (showInstructions) SettingsSubPage(title = stringResource(R.string.siwc_work_instructions), onBack = { showInstructions = false }) {
        DsHintBanner(text = stringResource(R.string.siwc_work_instructions_hint))
        DsTextField(value = instructionsDraft, onValueChange = { if (it.length <= 12_000) instructionsDraft = it },
            singleLine = false, minLines = 5, maxLines = 14, enabled = !streaming && !historyBusy,
            supportingText = "${instructionsDraft.length} / 12000")
        DsButton(text = stringResource(R.string.siwc_work_instructions_save), enabled = !streaming && !historyBusy,
            onClick = { chat.saveWorkInstructions(instructionsDraft); showInstructions = false })
    }
    if (showArtifacts) SettingsSubPage(title = stringResource(R.string.siwc_artifacts), onBack = { showArtifacts = false }) {
        if (artifacts.isEmpty()) DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.siwc_artifacts_empty))
        else DsSettingsGroup(artifacts.size) { index ->
            val artifact = artifacts[index]
            DsSettingsRow(title = artifact.name, subtitle = ai.antigem.data.files.FileKinds.formatSize(artifact.byteSize.toLong()),
                icon = DsRoundedIcons.File, showChevron = true, onClick = { previewArtifact = artifact; exportError = false; exportSaved = false })
        }
    }
    previewArtifact?.let { artifact ->
        SettingsSubPage(title = artifact.name, onBack = { previewArtifact = null }) {
            DsButton(text = stringResource(R.string.siwc_artifact_export), kind = DsButtonKind.PRIMARY,
                enabled = exporting == null && !exportWriting, onClick = {
                    exportingPdf = false
                    exporting = artifact
                    exportSaved = false; exportError = false
                    try {
                        exportFile.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = artifact.mimeType
                            putExtra(Intent.EXTRA_TITLE, artifact.name)
                        })
                    } catch (_: Exception) { exporting = null; exportError = true }
                })
            if (activeProject != null && artifacts.any { it.id == artifact.id }) {
                DsButton(text = stringResource(R.string.siwc_project_promote), kind = DsButtonKind.TEXT,
                    enabled = !streaming && !historyBusy && !loading && activeProject.sources.none { it.id == artifact.id },
                    onClick = { chat.promoteArtifact(artifact.id) })
                if (activeProject.sources.any { it.id == artifact.id }) DsHintBanner(text = stringResource(R.string.siwc_project_promoted))
            }
            if (artifact.mimeType in setOf("text/plain", "text/markdown")) {
                DsButton(text = stringResource(R.string.siwc_artifact_pdf), kind = DsButtonKind.TEXT,
                    enabled = exporting == null && !exportWriting, onClick = {
                        exporting = artifact; exportingPdf = true
                        exportSaved = false; exportError = false
                        try {
                            exportFile.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/pdf"
                                putExtra(Intent.EXTRA_TITLE, artifact.name.substringBeforeLast('.') + ".pdf")
                            })
                        } catch (_: Exception) { exporting = null; exportingPdf = false; exportError = true }
                    })
            }
            if (exportWriting) DsLoadingRow(label = stringResource(R.string.shared_tools_working))
            if (exportSaved) DsHintBanner(text = stringResource(R.string.siwc_artifact_saved))
            if (exportError) DsHintBanner(text = stringResource(R.string.siwc_artifact_error), tone = DsStatusTone.DANGER)
            SelectionContainer {
                if (artifact.mimeType == "text/markdown") MarkdownContent(content = artifact.content)
                else Text(artifact.content)
            }
        }
    }
    if (showMcp) SettingsSubPage(title = "MCP", onBack = { showMcp = false }) {
        DsHintBanner(text = stringResource(R.string.siwc_mcp_scope))
        if (mcpOptions.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.siwc_mcp_empty))
        else DsSettingsGroup(mcpOptions.size) { index ->
            val option = mcpOptions[index]
            DsSettingsRow(title = option.name, subtitle = option.host, trailing = {
                DsSwitch(checked = option.id in mcpSelected, enabled = !streaming,
                    onCheckedChange = { chat.selectMcp(option.id, it) })
            })
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.shared_mcp_refresh), icon = DsRoundedIcons.Refresh, onClick = chat::refreshMcp)
        }
    }
    if (showProjects) SiwcWorkProjectsPage(chat, onDismiss = { showProjects = false }, onStarted = {
        showProjects = false; onProjectStarted()
    })
}
