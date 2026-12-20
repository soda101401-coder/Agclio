package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.files.AttachedFiles
import ai.antigem.data.local.RuntimeEnvironmentIdentity
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.skills.AgentSkillDto
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.dsSheetHeightCap
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private const val APP_SKILL_MIME = "text/markdown"

private data class AppSkillTarget(
    val origin: ChatViewModel.SendOrigin,
    val effectiveAgent: AgentKind,
    val runtime: RuntimeEnvironmentIdentity,
    val focus: Pair<String?, Long>,
)

private fun ChatViewModel.appSkillTarget(context: Context): AppSkillTarget? {
    val origin = currentSendOrigin()
    val runtime = RuntimeEnvironments.current(context)
    if (origin.paseo || origin.cloud || origin.localRuntimeId != runtime.id || !runtime.isInstalled) return null
    val agent = origin.agent ?: newChatAgent.value
    val attachable = if (isAcpActive) {
        acpBackend.supportsDirectAttachment(origin.conversationId, APP_SKILL_MIME)
    } else agent in setOf(AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.AGY)
    if (!attachable) return null
    return AppSkillTarget(origin, agent, runtime.identity, attachmentFocus())
}

private fun ChatViewModel.stageAppSkill(
    context: Context, target: AppSkillTarget, skill: AgentSkillDto, body: String,
) {
    val bytes = appSkillMessageBytes(skill.id, body) ?: return
    viewModelScope.launch {
        prepareAttachments(target.focus) {
            if (appSkillTarget(context) != target) return@prepareAttachments
            val priorBytes = _attachments.value.filter {
                !it.reference && AttachedFiles.isInlineTextMime(it.mimeType.orEmpty())
            }.sumOf { it.size }
            if (priorBytes + bytes.size > 1024 * 1024) {
                AppToastHelper.showToast(context.getString(R.string.chat_app_skill_unavailable), ChatToastType.ERROR)
                return@prepareAttachments
            }
            val attachment = ChatAttachment(
                id = newAttachmentId(), name = "${skill.id}-SKILL.md", path = "",
                size = bytes.size.toLong(), mimeType = APP_SKILL_MIME,
                base64 = java.util.Base64.getEncoder().encodeToString(bytes),
            )
            var saved: ChatAttachment? = null
            try {
                withContext(Dispatchers.IO + NonCancellable) {
                    saved = AttachedFiles.saveLocal(context, attachment, bytes.inputStream())
                }
                coroutineContext.ensureActive()
                if (appSkillTarget(context) == target) {
                    _attachments.value = _attachments.value + checkNotNull(saved)
                    saved = null // The ordinary draft attachment now owns the file.
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                AppToastHelper.showToast(context.getString(R.string.chat_app_skill_unavailable), ChatToastType.ERROR)
            } finally {
                saved?.let { unused ->
                    withContext(Dispatchers.IO + NonCancellable) { AttachedFiles.discardLocal(context, unused) }
                }
            }
        }
    }
}

/** Keeps the existing Skills action and its native slash-command path. */
@Composable
internal fun chatAppSkillAction(
    viewModel: ChatViewModel,
    draftKey: String,
    selectedModelId: String,
    interactive: Boolean,
    onNativeCommands: () -> Unit,
): () -> Unit {
    val context = LocalContext.current.applicationContext
    var target by remember(draftKey, selectedModelId, interactive) { mutableStateOf<AppSkillTarget?>(null) }
    val opened = target
    if (interactive && opened != null) {
        AppSkillPicker(opened.runtime.id, onDismiss = { target = null }, onNativeCommands = {
            target = null
            onNativeCommands()
        }) { skill, body ->
            target = null
            if (viewModel.appSkillTarget(context) == opened) {
                viewModel.stageAppSkill(context, opened, skill, body)
            } else {
                AppToastHelper.showToast(context.getString(R.string.chat_app_skill_target_changed), ChatToastType.INFO)
            }
        }
    }
    return {
        val next = if (interactive) viewModel.appSkillTarget(context) else null
        if (next != null && draftKey == (next.origin.conversationId ?: "new")) target = next
        else onNativeCommands()
    }
}

@Composable
private fun AppSkillPicker(
    runtimeId: String,
    onDismiss: () -> Unit,
    onNativeCommands: () -> Unit,
    onAttach: (AgentSkillDto, String) -> Unit,
) {
    var skills by remember(runtimeId) { mutableStateOf<List<AgentSkillDto>?>(null) }
    var selected by remember(runtimeId) { mutableStateOf<AgentSkillDto?>(null) }
    var body by remember(runtimeId) { mutableStateOf<String?>(null) }
    var listFailed by remember(runtimeId) { mutableStateOf(false) }
    var previewFailed by remember(runtimeId) { mutableStateOf(false) }
    LaunchedEffect(runtimeId) {
        val result = AgentSkillsClient.list(null, AgentSkillsClient.Target(runtimeId, null))
        coroutineContext.ensureActive()
        skills = result.getOrNull()?.skills?.filter { it.kind == "skill" }
        listFailed = result.isFailure
    }
    val skill = selected
    if (skill != null) {
        LaunchedEffect(runtimeId, skill.id) {
            val raw = AgentSkillsClient.previewSharedLocal(skill.id, runtimeId).getOrNull()
            coroutineContext.ensureActive()
            body = raw?.takeIf { appSkillMessageBytes(skill.id, it) != null }
            previewFailed = body == null
        }
    }
    val preview = body
    fun dismiss() {
        if (skill == null) onDismiss()
        else { selected = null; body = null; previewFailed = false }
    }
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        imePadding = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.82f)
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSheetHeader(title = skill?.name ?: stringResource(R.string.chat_app_skill_title))
            DsMorphingContent(
                targetState = skill,
                direction = { from, to ->
                    when {
                        from == null && to != null -> 1
                        from != null && to == null -> -1
                        else -> 0
                    }
                },
                contentKey = { it?.id },
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                label = "app_skill_picker_body",
            ) { currentSkill ->
                if (currentSkill == null) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsGroupedCard {
                            DsSettingsRow(
                                title = stringResource(R.string.chat_app_skill_agent_commands),
                                icon = DsRoundedIcons.Terminal, showChevron = true, onClick = onNativeCommands,
                            )
                            if (!skills.isNullOrEmpty()) {
                                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                                    items(skills.orEmpty(), key = { it.id }) { entry ->
                                        DsSettingsRow(title = entry.name, subtitle = entry.description.takeIf { it.isNotBlank() },
                                            icon = DsRoundedIcons.Skills, showChevron = true, onClick = {
                                                body = null
                                                previewFailed = false
                                                selected = entry
                                            })
                                    }
                                }
                            }
                        }
                        when {
                            listFailed -> Text(stringResource(R.string.chat_app_skill_unavailable))
                            skills == null -> DsLoadingRow(stringResource(R.string.chat_app_skill_loading))
                            skills.orEmpty().isEmpty() -> DsSectionFooter(stringResource(R.string.chat_app_skill_empty))
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        when {
                            preview != null -> {
                                Text(preview)
                                DsSectionFooter(stringResource(R.string.chat_app_skill_preview_notice))
                            }
                            previewFailed -> Text(stringResource(R.string.chat_app_skill_unavailable))
                            else -> DsLoadingRow(stringResource(R.string.chat_app_skill_loading))
                        }
                    }
                }
            }
            DsActionPair(
                secondaryLabel = stringResource(if (skill == null) R.string.chat_app_skill_close else R.string.chat_app_skill_back),
                primaryLabel = stringResource(R.string.chat_app_skill_attach),
                onSecondary = ::dismiss,
                onPrimary = { if (skill != null && preview != null) onAttach(skill, preview) },
                primaryEnabled = skill != null && preview != null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
