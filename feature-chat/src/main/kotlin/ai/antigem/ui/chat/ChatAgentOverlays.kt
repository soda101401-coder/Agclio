package ai.antigem.ui.chat


import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeSessionFacade
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QuotaSummaryResponse
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.models.ModelSelectorBottomSheet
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
        ai.antigem.ui.cloud.CloudProjectsDialog(
            startWithCreate = showCloudCreate,
            onStartChatIn = { projectId ->
                onDismissCloudProjects()
                ai.antigem.data.session.RustBridgeControlStore.selectAgyCloudProject(projectId)
                onStartChatInCloudProject(projectId)
            },
            onDismiss = onDismissCloudProjects
        )
    }
    if (showCloudPreview && currentConv?.isCloud == true) {
        val previewConvId = currentConv.id
        val previewPorts = remember(messages) { ai.antigem.ui.cloud.cloudPreviewPorts(messages) }
        ai.antigem.ui.cloud.CloudPreviewChooser(
            suggestedPorts = previewPorts,
            onOpenInApp = { port ->
                onDismissCloudPreview()
                onOpenCloudPreviewInApp(previewConvId to port)
            },
            onOpenInBrowser = { port ->
                onDismissCloudPreview()
                runCatching {
                    val url = ai.antigem.data.agent.agy.CloudPreviewServer.urlFor(previewConvId, port)
                    context.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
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
        val previewPorts = remember(messages) { ai.antigem.ui.cloud.cloudPreviewPorts(messages) }
        ai.antigem.ui.cloud.CloudPreviewDialog(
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
    routedControls: ai.antigem.data.agent.AgentChatControls?,
    isClaudeChat: Boolean,
    isCodexChat: Boolean,
    isOpenCodeChat: Boolean,
    isDshChat: Boolean = false,
    claudeBackend: ClaudeSessionFacade,
    claudeAccount: ClaudeAccountManager,
    codexBackend: CodexSessionFacade,
    openCodeBackend: OpenCodeSessionFacade,
    dshBackend: ai.antigem.data.agent.dsh.DshChatBackend? = null,
    selectedModelId: String,
    enabledModels: List<AiModel>,
    quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse?,
    isRefreshingModels: Boolean,
    showModelSelector: Boolean,
    onRefreshQuotas: () -> Unit,
    onSelectModel: (String?, String) -> Unit,
    onReconnectControls: () -> Unit,
    tools: ai.antigem.ui.models.ModelChoiceTools?,
    onDismissModelSelector: () -> Unit
) {
    if (!showModelSelector || tools == null) return
    if (currentConv?.acpProvider != null) {
        val id = currentConv.id
        val controls = routedControls?.takeIf { it.conversationId == id }
        val connected = controls?.connection == AgentConnection.READY && currentConv.sessionId.isNotBlank()
        val canReconnect = canReconnectAcpModelPicker(currentConv.sessionId, controls?.connection)
        val awaitingSessionModels = currentConv.sessionId.isNotBlank() && currentConv.parentConversationId == null &&
            !currentConv.readOnly && !currentConv.isCloud &&
            (controls?.connection == AgentConnection.DISCONNECTED || controls?.connection == AgentConnection.CONNECTING)
        androidx.compose.runtime.key(id, currentConv.acpProvider) {
            ai.antigem.ui.models.AdvertisedModelSheet(
                models = if (awaitingSessionModels) emptyList() else controls?.models.orEmpty(),
                selectedModelId = controls?.modelId.orEmpty(),
                refreshing = controls?.connection == AgentConnection.CONNECTING,
                onRefresh = onReconnectControls.takeIf { canReconnect },
                onSelect = { modelId -> onSelectModel(id, modelId) },
                onDismiss = onDismissModelSelector,
                enabled = connected,
                tools = tools,
                emptyMessage = if (awaitingSessionModels) stringResource(
                    if (controls?.connection == AgentConnection.CONNECTING) R.string.agclio_connection_connecting
                    else R.string.agclio_connection_disconnected
                ) else if (currentConv.sessionId.isBlank() && controls?.connection != AgentConnection.CONNECTING) {
                    stringResource(R.string.acp_start_model_unsupported)
                } else null,
            )
        }
    } else if (isClaudeChat) {
        ai.antigem.ui.claude.ClaudeModelSheet(tools, claudeBackend, claudeAccount, onDismissModelSelector)
    } else if (isCodexChat) {
        ai.antigem.ui.codex.CodexModelSheet(
            codexBackend,
            tools = tools,
            onDismiss = onDismissModelSelector
        )
    } else if (isOpenCodeChat) {
        ai.antigem.ui.opencode.OpenCodeModelSheet(
            openCodeBackend,
            tools = tools,
            onDismiss = onDismissModelSelector
        )
    } else if (isDshChat && dshBackend != null) {
        ai.antigem.ui.dsh.DshModelSheet(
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
        ai.antigem.ui.claude.ClaudeLoginDialog(claudeAccount, onDismissLogin)
    }
    if (showUsage) {
        ai.antigem.ui.claude.ClaudeUsageDialog(claudeAccount, claudeBackend, onDismissUsage)
    }
}
