package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.files.AttachedFiles
import com.agclio.data.local.RuntimeEnvironmentIdentity
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.skills.AgentSkillDto
import com.agclio.data.skills.AgentSkillsClient
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatAttachment
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsStatusTone
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
    if (origin.cloud || origin.localRuntimeId != runtime.id || !runtime.isInstalled) return null
    val agent = origin.agent ?: newChatAgent.value
    val attachable = if (isAcpActive) {
        origin.conversationId != null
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
    fun dismissPreview() {
        selected = null
        body = null
        previewFailed = false
    }
    val listState = rememberLazyListState()
    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        imePadding = false,
        dismissible = skill == null,
    ) {
        BackHandler(enabled = skill != null, onBack = ::dismissPreview)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSheetHeader(
                title = skill?.name ?: stringResource(R.string.chat_app_skill_title),
                leading = if (skill == null) null else {
                    {
                        DsIconButton(
                            icon = DsRoundedIcons.Back,
                            label = stringResource(R.string.chat_app_skill_back),
                            onClick = ::dismissPreview,
                        )
                    }
                },
                actions = if (skill == null) null else {
                    {
                        DsButton(
                            text = stringResource(R.string.chat_app_skill_attach),
                            kind = DsButtonKind.TEXT,
                            enabled = preview != null,
                            onClick = { if (preview != null) onAttach(skill, preview) },
                        )
                    }
                },
            )
            DsMorphingContent(
                targetState = skill,
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                direction = { _, to -> if (to == null) -1 else 1 },
                contentKey = { it?.id },
                label = "chat_app_skill_route",
            ) { shown ->
                if (shown == null) {
                    LazyColumn(modifier = Modifier.fillMaxWidth(), state = listState) {
                        item(key = "native-commands") {
                            DsSettingsRow(
                                title = stringResource(R.string.chat_app_skill_agent_commands),
                                icon = DsRoundedIcons.Terminal,
                                showChevron = true,
                                onClick = { if (selected == null) onNativeCommands() },
                            )
                        }
                        items(skills.orEmpty(), key = { "skill:${it.id}" }) { entry ->
                            DsInsetDivider()
                            DsSettingsRow(
                                title = entry.name,
                                subtitle = entry.description.takeIf { it.isNotBlank() },
                                icon = DsRoundedIcons.Skills,
                                showChevron = true,
                                onClick = {
                                    if (selected == null) {
                                        body = null
                                        previewFailed = false
                                        selected = entry
                                    }
                                },
                            )
                        }
                        when {
                            listFailed -> item(key = "list-failed") {
                                DsHintBanner(text = stringResource(R.string.chat_app_skill_unavailable), tone = DsStatusTone.DANGER)
                            }
                            skills == null -> item(key = "list-loading") {
                                DsLoadingRow(stringResource(R.string.chat_app_skill_loading))
                            }
                            skills.orEmpty().isEmpty() -> item(key = "list-empty") {
                                DsSectionFooter(stringResource(R.string.chat_app_skill_empty))
                            }
                        }
                    }
                } else {
                    DsSheetScrollColumn(
                        contentPadding = PaddingValues(top = AgclioDesign.spacing.xs),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        // Outgoing content must never render documents read for another selection.
                        if (shown.id == selected?.id) {
                            when {
                                preview != null -> {
                                    Text(preview)
                                    DsSectionFooter(stringResource(R.string.chat_app_skill_preview_notice))
                                }
                                previewFailed -> DsHintBanner(
                                    text = stringResource(R.string.chat_app_skill_unavailable),
                                    tone = DsStatusTone.DANGER,
                                )
                                else -> DsLoadingRow(stringResource(R.string.chat_app_skill_loading))
                            }
                        }
                    }
                }
            }
        }
    }
}
