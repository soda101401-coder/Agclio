package com.agclio.ui.chat

import com.agclio.ui.components.openExternalUrl


import com.agclio.core.resources.R
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.claude.ClaudeAccountManager
import com.agclio.data.agent.claude.ClaudeSessionFacade
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ModelQuota
import com.agclio.domain.model.QuotaSummaryResponse
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsInsetBlock
import com.agclio.ui.models.ModelSelectorBottomSheet
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow

/**
 * Antigravity Cloud Agents dialogs (projects/create, preview chooser, in-app preview, run command).
 */
@Composable
internal fun ChatCloudDialogsHost(
    currentConv: Conversation?,
    messages: List<ChatMessage>,
    showCloudProjects: Boolean,
    showCloudCreate: Boolean,
    onDismissCloudProjects: () -> Unit,
    onStartChatInCloudProject: (String) -> Unit,
    showCloudPreview: Boolean,
    onDismissCloudPreview: () -> Unit,
    cloudPreviewInApp: Pair<String, Int>?,
    onOpenCloudPreviewInApp: (Pair<String, Int>) -> Unit,
    onDismissCloudPreviewInApp: () -> Unit,
) {
    val context = LocalContext.current
    if (showCloudProjects || showCloudCreate) {
        com.agclio.ui.cloud.CloudProjectsDialog(
            startWithCreate = showCloudCreate,
            onStartChatIn = { projectId ->
                onDismissCloudProjects()
                com.agclio.data.session.RustBridgeControlStore.selectAgyCloudProject(projectId)
                onStartChatInCloudProject(projectId)
            },
            onDismiss = onDismissCloudProjects
        )
    }
    if (showCloudPreview && currentConv?.isCloud == true) {
        val previewConvId = currentConv.id
        val previewPorts = remember(messages) { com.agclio.ui.cloud.cloudPreviewPorts(messages) }
        com.agclio.ui.cloud.CloudPreviewChooser(
            suggestedPorts = previewPorts,
            onOpenInApp = { port ->
                onDismissCloudPreview()
                onOpenCloudPreviewInApp(previewConvId to port)
            },
            onOpenInBrowser = { port ->
                onDismissCloudPreview()
                runCatching {
                    val url = com.agclio.data.agent.agy.CloudPreviewServer.urlFor(previewConvId, port)
                    openExternalUrl(context, url).getOrThrow()
                }.onFailure {
                    AppToastHelper.showToast(
                        context.getString(R.string.main_ui_couldn_t_open_the_browser, it.message),
                        ChatToastType.ERROR
                    )
                }
            },
            onDismiss = onDismissCloudPreview
        )
    }
    cloudPreviewInApp?.let { (convId, port) ->
        val previewPorts = remember(messages) { com.agclio.ui.cloud.cloudPreviewPorts(messages) }
        com.agclio.ui.cloud.CloudPreviewDialog(
            conversationId = convId,
            suggestedPorts = previewPorts,
            initialPort = port,
            onDismiss = onDismissCloudPreviewInApp
        )
    }
}

/**
 * Agent-aware model lists. Session controls are handled by the shared composer popover.
 */
@Composable
internal fun ChatModelSheetsHost(
    currentConv: Conversation?,
    routedControls: com.agclio.data.agent.AgentChatControls?,
    draftAcpControls: DraftQuickPanelPresentation? = null,
    isClaudeChat: Boolean,
    isCodexChat: Boolean,
    isOpenCodeChat: Boolean,
    isDshChat: Boolean = false,
    claudeBackend: ClaudeSessionFacade,
    claudeAccount: ClaudeAccountManager,
    codexBackend: CodexSessionFacade,
    openCodeBackend: OpenCodeSessionFacade,
    dshBackend: com.agclio.data.agent.dsh.DshChatBackend? = null,
    selectedModelId: String,
    enabledModels: List<AiModel>,
    quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse?,
    isRefreshingModels: Boolean,
    showModelSelector: Boolean,
    onRefreshQuotas: () -> Unit,
    onSelectModel: (String?, String) -> Unit,
    onReconnectControls: () -> Unit,
    tools: com.agclio.ui.models.ModelChoiceTools?,
    onDismissModelSelector: () -> Unit
) {
    if (!showModelSelector || tools == null) return
    if (currentConv?.acpProvider != null) {
        val id = currentConv.id
        val controls = routedControls?.takeIf { it.conversationId == id }
        val draft = currentConv.sessionId.isBlank()
        val draftModels = draftAcpControls?.groups?.firstOrNull {
            it.category == com.agclio.data.agent.AgentControlCategory.MODEL
        }
        val models = if (draft) draftModels?.options.orEmpty().map {
            AiModel(id = it.id, displayName = it.label, description = it.description)
        } else controls?.models.orEmpty()
        val selected = if (draft) draftModels?.options?.firstOrNull { it.selected }?.id.orEmpty()
            else controls?.modelId.orEmpty()
        val canReconnect = canReconnectAcpModelPicker(currentConv.sessionId, controls?.connection)
        val refreshing = if (draft) draftAcpControls?.loading == true else controls?.connection == AgentConnection.CONNECTING
        androidx.compose.runtime.key(id, currentConv.acpProvider) {
            com.agclio.ui.models.AdvertisedModelSheet(
                models = models,
                selectedModelId = selected,
                refreshing = refreshing,
                onRefresh = if (draft) draftAcpControls?.retry else onReconnectControls.takeIf { canReconnect },
                onSelect = { modelId ->
                    if (draft) draftModels?.options?.firstOrNull { it.id == modelId }?.onSelect?.invoke()
                    else onSelectModel(id, modelId)
                },
                onDismiss = onDismissModelSelector,
                enabled = !currentConv.readOnly && models.isNotEmpty(),
                tools = tools,
                emptyMessage = if (!draft && models.isEmpty() && canReconnect) stringResource(
                    if (refreshing) R.string.agclio_connection_connecting else R.string.agclio_connection_disconnected
                ) else if (draft && models.isEmpty() && !refreshing && draftAcpControls?.retry == null)
                    stringResource(R.string.acp_start_model_unsupported) else null,
            )
        }
    } else if (isClaudeChat) {
        com.agclio.ui.claude.ClaudeModelSheet(tools, claudeBackend, claudeAccount, onDismissModelSelector)
    } else if (isCodexChat) {
        com.agclio.ui.codex.CodexModelSheet(
            codexBackend,
            tools = tools,
            onDismiss = onDismissModelSelector
        )
    } else if (isOpenCodeChat) {
        com.agclio.ui.opencode.OpenCodeModelSheet(
            openCodeBackend,
            tools = tools,
            onDismiss = onDismissModelSelector
        )
    } else if (isDshChat && dshBackend != null) {
        com.agclio.ui.dsh.DshModelSheet(
            backend = dshBackend,
            onSelectModel = { modelId -> onSelectModel(currentConv?.id, modelId) },
            tools = tools,
            onDismiss = onDismissModelSelector
        )
    } else {
        ModelSelectorBottomSheet(
            tools = tools,
            selectedModelId = selectedModelId,
            availableModels = enabledModels,
            quotas = quotas,
            quotaSummary = quotaSummary,
            isRefreshing = isRefreshingModels,
            onRefresh = onRefreshQuotas,
            onSelectModel = { modelId -> onSelectModel(currentConv?.id, modelId) },
            onDismiss = onDismissModelSelector
        )
    }

}

/**
 * Claude-specific account login and plan usage dialogs.
 */
@Composable
internal fun ChatClaudeDialogsHost(
    claudeAccount: ClaudeAccountManager,
    claudeBackend: ClaudeSessionFacade,
    showLogin: Boolean,
    onDismissLogin: () -> Unit,
    showUsage: Boolean,
    onDismissUsage: () -> Unit
) {
    if (showLogin) {
        com.agclio.ui.claude.ClaudeLoginDialog(claudeAccount, onDismissLogin)
    }
    if (showUsage) {
        com.agclio.ui.claude.ClaudeUsageDialog(claudeAccount, claudeBackend, onDismissUsage)
    }
}
