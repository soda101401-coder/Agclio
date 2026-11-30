package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.openai.SiwcAccount
import ai.antigem.data.agent.openai.SiwcAccounts
import ai.antigem.data.agent.openai.SiwcWorkBudget
import ai.antigem.data.agent.openai.SiwcWorkArtifact
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.ui.components.PlanProgressCard
import ai.antigem.ui.components.MarkdownContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import android.content.Intent
import android.app.Activity
import ai.antigem.data.agent.openai.SiwcWorkHistoryItem
import ai.antigem.ui.components.TurnStatusPill
import ai.antigem.data.agent.openai.SiwcDirectChat
import ai.antigem.data.agent.openai.SiwcException
import ai.antigem.data.agent.openai.SiwcInputLimits
import ai.antigem.data.files.ImageShrinker
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.AgentToolCallCard
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelFamily
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.UserMessageBubble
import ai.antigem.ui.components.ProviderBrandLogo
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.models.ModelChoiceSheet
import ai.antigem.ui.models.ModelChoiceRow
import ai.antigem.ui.models.ModelChoiceMessage
import ai.antigem.ui.models.modelMatches
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Work conversation using the existing composer, status, messages and model choice components. */
@Composable
fun SiwcDirectChatDialog(account: SiwcAccount, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val chat = remember(account.id) { SiwcDirectChat.get(context, account) }
    val messages by chat.messages.collectAsState()
    val models by chat.models.collectAsState()
    val modelId by chat.modelId.collectAsState()
    val loading by chat.loading.collectAsState()
    val streaming by chat.streaming.collectAsState()
    val error by chat.error.collectAsState()
    val notice by chat.notice.collectAsState()
    val attachments by chat.attachments.collectAsState()
    val efforts by chat.efforts.collectAsState()
    val effort by chat.effort.collectAsState()
    val mcpOptions by chat.mcpOptions.collectAsState()
    val mcpSelected by chat.mcpSelected.collectAsState()
    val mcpApproval by chat.approval.collectAsState()
    val ready by chat.ready.collectAsState()
    val runState by chat.runState.collectAsState()
    val history by chat.history.collectAsState()
    val historyBusy by chat.historyBusy.collectAsState()
    val historyError by chat.historyError.collectAsState()
    val currentId by chat.conversationId.collectAsState()
    val budget by chat.budget.collectAsState()
    val webSearch by chat.webSearch.collectAsState()
    val workTools by chat.workTools.collectAsState()
    val plan by chat.plan.collectAsState()
    val artifacts by chat.artifacts.collectAsState()
    val workInstructions by chat.workInstructions.collectAsState()
    val projects by chat.projects.collectAsState()
    val projectId by chat.projectId.collectAsState()
    val projectsAvailable by chat.projectsAvailable.collectAsState()
    val activeProject = projects.firstOrNull { it.id == projectId }
    var showProjects by remember { mutableStateOf(false) }
    var projectOnlyHistory by remember(projectId) { mutableStateOf(projectId != null) }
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
    var showHistory by remember { mutableStateOf(false) }
    var showWorkOptions by remember { mutableStateOf(false) }
    var deleteRecord by remember { mutableStateOf<SiwcWorkHistoryItem?>(null) }
    var showMcp by remember { mutableStateOf(false) }
    var attachmentMenu by remember { mutableStateOf(false) }
    var preparing by remember { mutableStateOf(false) }

    fun prepare(uris: List<Uri>) {
        if (!ready || historyBusy || preparing || streaming || uris.isEmpty()) return
        preparing = true
        scope.launch {
            try {
                var failureCode: String? = null
                val remaining = (SiwcInputLimits.MAX_ATTACHMENTS_PER_TURN - chat.attachments.value.size).coerceAtLeast(0)
                for (uri in uris.take(remaining)) {
                    try { chat.addAttachment(withContext(Dispatchers.IO) { prepareSiwcAttachment(context, uri) })?.let { failureCode = it } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: SiwcException) { failureCode = failure.code }
                    catch (_: Exception) { failureCode = "attachment_read_failed" }
                }
                if (uris.size > remaining) failureCode = "attachment_count_limit"
                failureCode?.let(chat::attachmentError)
            } finally { preparing = false }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { prepare(it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { prepare(it) }
    val draft = rememberTextFieldState()
    val listState = rememberLazyListState()
    var modelSheet by remember { mutableStateOf(false) }
    var confirmNew by remember { mutableStateOf(false) }
    var confirmContinuation by remember { mutableStateOf(false) }
    LaunchedEffect(chat, ready) { if (ready) chat.refreshModels() }
    LaunchedEffect(currentId, messages.size) {
        if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex)
    }
    val selection = models.firstOrNull { it.id == modelId }
    SettingsSubPage(title = stringResource(R.string.siwc_direct_chat), scrollContent = false,
        onBack = onDismiss) {
        DsSettingsGroup(5) { index ->
            when (index) {
            0 -> DsSettingsRow(title = account.email ?: stringResource(R.string.siwc_registration),
                subtitle = stringResource(R.string.siwc_plan_enabled), icon = DsRoundedIcons.Account,
                trailing = { DsButton(text = stringResource(R.string.siwc_direct_new), kind = DsButtonKind.TEXT,
                    enabled = ready && !streaming && !preparing && !historyBusy && !loading, onClick = { if (attachments.isNotEmpty()) confirmNew = true else { chat.newConversation(); draft.clearText() } }) })
            1 -> DsSettingsRow(title = stringResource(R.string.siwc_work_history), icon = DsRoundedIcons.File,
                showChevron = true, enabled = ready && !streaming && !preparing && !historyBusy && !loading,
                onClick = { chat.refreshHistory(); showHistory = true })
            2 -> DsSettingsRow(title = stringResource(R.string.siwc_artifacts), icon = DsRoundedIcons.File,
                trailingText = artifacts.size.toString(), showChevron = true, enabled = ready && !historyBusy,
                onClick = { showArtifacts = true })
            3 -> DsSettingsRow(title = stringResource(R.string.siwc_projects),
                subtitle = activeProject?.name ?: stringResource(if (projectId != null) R.string.siwc_project_unavailable else R.string.siwc_project_none),
                icon = DsRoundedIcons.File, showChevron = true, enabled = ready && !streaming && !historyBusy && !preparing && !loading,
                onClick = { showProjects = true })
            else -> DsSettingsRow(title = stringResource(R.string.siwc_work_options), icon = DsRoundedIcons.Settings,
                showChevron = true, enabled = ready && !streaming, onClick = { showWorkOptions = true })
            }
        }
        TurnStatusPill(snapshot = runState)
        if (plan.isNotEmpty()) PlanProgressCard(StructuredBlock.PlanProgress(id = "siwc-plan:" + currentId,
            title = stringResource(R.string.siwc_work_plan), steps = plan))
        historyError?.let { code ->
            DsHintBanner(text = stringResource(R.string.siwc_error, code), tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.siwc_work_history), onAction = { chat.refreshHistory(); showHistory = true })
        }
        if (messages.isEmpty()) {
            DsHintBanner(text = stringResource(R.string.siwc_direct_chat_temporary))
            DsHintBanner(text = stringResource(R.string.siwc_attachment_limits))
        }
        if (loading || historyBusy || (!ready && error == null)) DsLoadingRow(label = stringResource(R.string.shared_tools_working))
        error?.let { code ->
            DsHintBanner(text = stringResource(R.string.siwc_error, code), tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.agent_sheet_ui_refresh), onAction = { if (!ready) chat.retryHistory() else chat.refreshModels() })
        }
        notice?.let {
            DsHintBanner(text = stringResource(if (it == SiwcDirectChat.Notice.STOPPED)
                R.string.siwc_direct_stopped else R.string.siwc_direct_incomplete),
                actionLabel = if (!streaming && ready && !historyBusy && messages.any { m -> m.role == MessageRole.USER })
                    stringResource(R.string.siwc_prepare_continuation) else null,
                onAction = {
                    if (draft.text.isNotBlank()) confirmContinuation = true
                    else chat.prepareContinuation()?.let { prompt ->
                        draft.edit { replace(0, length, prompt) }
                    }
                })
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            items(messages, key = { it.id }) { message ->
                if (message.role == MessageRole.USER) UserMessageBubble(message = message, canEdit = false)
                else Column {
                    message.toolCalls.forEach { call -> AgentToolCallCard(toolCall = call) }
                    MessageBubble(message = message.copy(toolCalls = emptyList()), modelId = message.modelId.orEmpty(), canRetry = false)
                }
            }
        }
        ChatInputBar(
            selectedModel = selection ?: AiModel("", stringResource(R.string.siwc_direct_select_model),
                family = ModelFamily.OTHER, supportsThinking = false, supportsImages = false),
            quota = null, textFieldState = draft,
            onOpenModelSelector = { if (!streaming) modelSheet = true },
            isStreaming = streaming,
            onSendMessage = { if (!preparing && chat.send(it)) draft.clearText() },
            attachments = attachments, isUploadingAttachment = preparing,
            onRemoveAttachment = chat::removeAttachment,
            onAttachClick = { if (ready && !historyBusy && !streaming && !preparing) attachmentMenu = true },
            isAttachmentMenuOpen = attachmentMenu,
            onStopStreaming = chat::stop,
            isOnline = ready && selection != null && !loading && !historyBusy,
            offlineMessage = stringResource(R.string.siwc_direct_select_model),
            modelAgent = AgentKind.CODEX,
            showAttachmentButton = !streaming, allowQueueWhileStreaming = false,
        )
    }
    if (attachmentMenu) AttachmentSelectorBottomSheet(
        onPickImage = { photos.launch("image/*") }, onTakePhoto = {},
        onPickFile = { files.launch("*/*") }, onPickFromFiles = {},
        onDismiss = { attachmentMenu = false }, showCamera = false, showWorkspace = false,
        onOpenMcp = { chat.refreshMcp(); showMcp = true }
    )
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
    mcpApproval?.let { request ->
        DsConfirmDialog(title = stringResource(R.string.siwc_mcp_approve),
            message = stringResource(R.string.siwc_mcp_arguments, request.server, request.host, request.tool, request.arguments),
            confirmLabel = stringResource(R.string.codex_chat_ui_allow), dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { chat.answerMcp(request.id, true) }, onDismiss = { chat.answerMcp(request.id, false) })
    }
    if (modelSheet) ModelChoiceSheet(
        onDismiss = { modelSheet = false }, refreshing = loading, onRefresh = chat::refreshModels,
        modelCount = models.size
    ) { query, noMatches, choose ->
        val shown = models.filter { modelMatches(query, it.id, it.displayName) }
        itemsIndexed(shown, key = { _, model -> model.id }) { index, model ->
            ModelChoiceRow(title = model.displayName, description = model.id, index = index, count = shown.size,
                selected = model.id == modelId, onSelect = { choose { chat.selectModel(model.id) } },
                leading = { ProviderBrandLogo(providerId = "openai", size = 24.dp) })
        }
        if (query.isBlank() && efforts.isNotEmpty()) {
            item("effort-heading") { ModelChoiceMessage(stringResource(R.string.siwc_reasoning_effort)) }
            val choices = listOf<String?>(null) + efforts
            itemsIndexed(choices, key = { _, value -> "effort:" + (value ?: "default") }) { index, value ->
                ModelChoiceRow(title = value ?: stringResource(R.string.siwc_reasoning_default),
                    description = "", index = index, count = choices.size, selected = effort == value,
                    enabled = !streaming && !loading, onSelect = { chat.selectEffort(value) })
            }
        }
        if (shown.isEmpty()) item("empty") {
            ModelChoiceMessage(if (query.isNotBlank()) noMatches else stringResource(R.string.siwc_no_models))
        }
    }
    if (confirmNew) DsConfirmDialog(title = stringResource(R.string.siwc_direct_new),
        message = stringResource(R.string.siwc_direct_new_confirm),
        confirmLabel = stringResource(R.string.siwc_direct_new), dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { confirmNew = false; chat.newConversation(); draft.clearText() },
        onDismiss = { confirmNew = false })
    if (confirmContinuation) DsConfirmDialog(title = stringResource(R.string.siwc_prepare_continuation),
        message = stringResource(R.string.siwc_continue_replace),
        confirmLabel = stringResource(R.string.siwc_prepare_continuation), dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { confirmContinuation = false; chat.prepareContinuation()?.let { prompt -> draft.edit { replace(0, length, prompt) } } },
        onDismiss = { confirmContinuation = false })
    if (showProjects) SiwcWorkProjectsPage(chat, onDismiss = { showProjects = false }, onStarted = {
        draft.clearText(); showProjects = false
    })
    if (showWorkOptions) SettingsSubPage(title = stringResource(R.string.siwc_work_options), onBack = { showWorkOptions = false }) {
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
    if (showHistory) SettingsSubPage(title = stringResource(R.string.siwc_work_history), onBack = { showHistory = false }) {
        if (historyBusy) DsLoadingRow(label = stringResource(R.string.shared_tools_working))
        if (projectId != null) DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.siwc_project_history_only), trailing = {
                DsSwitch(checked = projectOnlyHistory, onCheckedChange = { projectOnlyHistory = it })
            })
        }
        val shownHistory = history.filter { !projectOnlyHistory || it.projectId == projectId }
        if (!historyBusy && shownHistory.isEmpty()) DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.siwc_history_empty))
        shownHistory.forEach { record ->
            DsGroupedCard {
                DsSettingsRow(title = if (record.unreadable) stringResource(R.string.siwc_history_unreadable, record.title) else record.title,
                    subtitle = listOfNotNull(projects.firstOrNull { it.id == record.projectId }?.name,
                        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(record.updatedAt)), record.phase.defaultLabel()).joinToString(" · "),
                    showChevron = true, enabled = !record.unreadable && !historyBusy && !streaming,
                    onClick = { chat.openHistory(record.id); draft.clearText(); showHistory = false })
                DsSettingsRow(title = stringResource(R.string.siwc_history_delete), destructive = true, enabled = !historyBusy && !streaming,
                    onClick = { deleteRecord = record })
            }
        }
    }
    deleteRecord?.let { record ->
        DsConfirmDialog(title = stringResource(R.string.siwc_history_delete), message = record.title,
            confirmLabel = stringResource(R.string.siwc_history_delete), dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true, onConfirm = { chat.deleteHistory(record.id); deleteRecord = null },
            onDismiss = { deleteRecord = null })
    }
}

/** Read only the URI chosen by the user; no bridge upload or local workspace reference. */
private fun prepareSiwcAttachment(context: Context, uri: Uri): ChatAttachment {
    val resolver = context.contentResolver
    var name = "attachment"
    var size = -1L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst()) {
            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex >= 0 && !it.isNull(nameIndex)) name = it.getString(nameIndex)
            if (sizeIndex >= 0 && !it.isNull(sizeIndex)) size = it.getLong(sizeIndex)
        }
    }
    name = name.substringAfterLast('/').substringAfterLast('\\').replace("\u0000", "").take(180)
    val mime = resolver.getType(uri).orEmpty().lowercase()
    if (mime.startsWith("image/")) {
        // Reuse the app's image preprocessing. GIF is converted to a still JPEG via the shared decoder.
        // The provider's SIZE is untrusted. Force the shared scaled decoder rather than its
        // small-file passthrough, which otherwise reads the complete provider stream.
        val shrunk = ImageShrinker.fromUri(context, uri, mime, -1L)
            ?: throw SiwcException("unsupported_attachment")
        if (shrunk.bytes.isEmpty() || shrunk.bytes.size > SiwcInputLimits.MAX_ATTACHMENT_BYTES)
            throw SiwcException("attachment_too_large")
        return ChatAttachment(name = ImageShrinker.nameFor(name, shrunk), path = "", isImage = true,
            localUri = uri.toString(), size = shrunk.bytes.size.toLong(), mimeType = shrunk.mimeType,
            base64 = Base64.getEncoder().encodeToString(shrunk.bytes))
    }
    val type = SiwcInputLimits.documentMime(name) ?: throw SiwcException("unsupported_attachment")
    if (size > SiwcInputLimits.MAX_ATTACHMENT_BYTES) throw SiwcException("attachment_too_large")
    val bytes = resolver.openInputStream(uri)?.use { it.readNBytes(SiwcInputLimits.MAX_ATTACHMENT_BYTES + 1) }
        ?: throw SiwcException("attachment_read_failed")
    if (bytes.isEmpty() || bytes.size > SiwcInputLimits.MAX_ATTACHMENT_BYTES)
        throw SiwcException("attachment_too_large")
    return ChatAttachment(name = name, path = "", localUri = uri.toString(), size = bytes.size.toLong(),
        mimeType = type, base64 = Base64.getEncoder().encodeToString(bytes))
}
