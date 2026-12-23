package ai.antigem.ui.chat

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.acp.AcpDraftModels
import ai.antigem.data.agent.acp.AcpDraftModelsPhase
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeSessionFacade
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.data.agent.paseo.PaseoAgentSettings
import ai.antigem.data.agent.paseo.PaseoV2Controller
import ai.antigem.data.agent.paseo.PaseoWorkspace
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
import ai.antigem.ui.designsystem.DsSectionFooter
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Paseo-specific workspace and child task dialogs.
 * Reads workspaces, providers, and profiles directly from [PaseoV2Controller].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatPaseoDialogsHost(
    paseoBackend: PaseoV2Controller,
    currentConv: Conversation?,
    isPaseoChat: Boolean,
    paseoDraft: Boolean,
    boundPaseoWorkspace: PaseoWorkspace?,
    conversationDirectory: String,
    showWorkspaceDialog: Boolean,
    onDismissWorkspaceDialog: () -> Unit,
    delegateParentId: String?,
    onDismissDelegateDialog: () -> Unit
) {
    if (showWorkspaceDialog && isPaseoChat && !paseoDraft) {
        DsBottomSheet(onDismiss = onDismissWorkspaceDialog, skipPartiallyExpanded = true) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.xl)
                    .padding(bottom = AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Text(
                    text = "Paseo 会话工作区",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                boundPaseoWorkspace?.displayName?.takeIf { it.isNotBlank() }?.let { workspaceName ->
                    Text(
                        text = workspaceName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DsInsetBlock(modifier = Modifier.fillMaxWidth()) {
                    SelectionContainer {
                        Text(
                            text = conversationDirectory.ifBlank { "Daemon 未返回工作区目录。" },
                            style = AgclioDesign.typography.codeInline,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = AgclioDesign.spacing.md,
                                    vertical = AgclioDesign.spacing.sm
                                )
                        )
                    }
                }
            }
        }
    }
    val delegationParent = currentConv?.takeIf { it.id == delegateParentId && it.paseo }
    if (delegationParent != null) {
        val paseoWorkspaces by paseoBackend.workspaces.collectAsStateWithLifecycle()
        val paseoProviders by paseoBackend.providers.collectAsStateWithLifecycle()
        val paseoProfiles by paseoBackend.profiles.collectAsStateWithLifecycle()
        val workspaceMissing = stringResource(R.string.paseo_delegation_workspace_missing)
        val profileMissing = stringResource(R.string.paseo_delegation_profile_missing)
        PaseoChildTaskDialog(
            workspaces = paseoWorkspaces,
            providers = paseoProviders,
            profiles = paseoProfiles,
            initialWorkspaceId = delegationParent.paseoWorkspaceId,
            initialProviderId = delegationParent.paseoProvider,
            initialModelId = delegationParent.modelId,
            onDismiss = onDismissDelegateDialog,
            onCreate = { draft ->
                val workspace = paseoWorkspaces.firstOrNull { it.id == draft.workspaceId }
                    ?: error(workspaceMissing)
                val profile = draft.profileId?.let { selectedId ->
                    checkNotNull(paseoBackend.profiles.value.firstOrNull { it.id == selectedId }) { profileMissing }
                }
                paseoBackend.createAgent(
                    title = draft.title.ifBlank { "Paseo 子任务" },
                    cwd = workspace.workspaceDirectory.ifBlank { workspace.projectRootPath },
                    prompt = draft.prompt.trim(),
                    settings = profile?.toAgentSettings() ?: PaseoAgentSettings(
                        provider = draft.providerId,
                        model = draft.modelId.takeIf(String::isNotBlank)
                    ),
                    parentId = delegationParent.id,
                    requestedWorkspaceId = workspace.id,
                    idempotencyKey = draft.idempotencyKey,
                    openConversation = false
                )
            }
        )
    }
}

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
                ai.antigem.data.agent.agy.AgyCloud.select(projectId)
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
    acpDraftModels: AcpDraftModels,
    isClaudeChat: Boolean,
    isCodexChat: Boolean,
    isOpenCodeChat: Boolean,
    isDshChat: Boolean = false,
    isPaseoChat: Boolean,
    claudeBackend: ClaudeSessionFacade,
    claudeAccount: ClaudeAccountManager,
    codexBackend: CodexSessionFacade,
    openCodeBackend: OpenCodeSessionFacade,
    dshBackend: ai.antigem.data.agent.dsh.DshChatBackend? = null,
    paseoBackend: PaseoV2Controller,
    selectedModelId: String,
    enabledModels: List<AiModel>,
    quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse?,
    agyAcpQuotaGroupPicker: (@Composable () -> Unit)?,
    isRefreshingModels: Boolean,
    showModelSelector: Boolean,
    onRefreshQuotas: () -> Unit,
    onSelectModel: (String?, String) -> Unit,
    onReconnectControls: () -> Unit,
    onOpenCodexSettings: () -> Unit,
    onOpenOpenCodeProviders: () -> Unit,
    onOpenDshSettings: () -> Unit = {},
    onOpenPaseoSettings: () -> Unit,
    onOpenAcpSessionSettings: (AcpSessionSettingsTarget) -> Unit,
    onDismissModelSelector: () -> Unit
) {
    if (isClaudeChat) ai.antigem.ui.claude.ClaudeProviderSwitchDialog(claudeBackend)

    if (showModelSelector && currentConv?.acpProvider != null) {
        val id = currentConv.id
        // Observe optional draft results only inside the existing full model picker.
        val draftSignal by acpDraftModels.ui.collectAsStateWithLifecycle()
        val draft = acpDraftModels.current(id, draftSignal)
        val controls = routedControls?.takeIf { it.conversationId == id }
        val connected = controls?.connection == AgentConnection.READY && currentConv.sessionId.isNotBlank()
        val action = acpModelPickerAction(
            currentConv.sessionId, controls?.connection, draft?.phase, acpDraftModels.canLoad(id),
        )
        // Opening the picker explicitly requests model discovery, never a native chat.
        LaunchedEffect(id, currentConv.acpProvider) {
            if (draft == null && action == AcpModelPickerAction.LOAD_DRAFT) acpDraftModels.load(id)
        }
        val ready = !connected && draft?.phase == AcpDraftModelsPhase.READY
        val awaitingSessionModels = currentConv.sessionId.isNotBlank() && currentConv.parentConversationId == null &&
            !currentConv.readOnly && !currentConv.paseo && !currentConv.isCloud &&
            (controls?.connection == AgentConnection.DISCONNECTED || controls?.connection == AgentConnection.CONNECTING)
        val acpSettings = resolveAcpSessionSettingsTarget(currentConv, controls)
        val footer: (@Composable () -> Unit)? = if (ready) {
            { DsSectionFooter(text = stringResource(R.string.acp_start_model_pending)) }
        } else agyAcpQuotaGroupPicker
        androidx.compose.runtime.key(id, currentConv.acpProvider) {
            ai.antigem.ui.models.AdvertisedModelSheet(
                models = when {
                    ready -> draft?.models.orEmpty()
                    awaitingSessionModels -> emptyList()
                    else -> controls?.models.orEmpty()
                },
                selectedModelId = if (ready) draft?.modelId.orEmpty() else controls?.modelId.orEmpty(),
                refreshing = draft?.phase == AcpDraftModelsPhase.LOADING || controls?.connection == AgentConnection.CONNECTING,
                onRefresh = when (action) {
                    AcpModelPickerAction.LOAD_DRAFT -> { { acpDraftModels.load(id) } }
                    AcpModelPickerAction.RECONNECT -> onReconnectControls
                    AcpModelPickerAction.NONE -> null
                },
                onSelect = { modelId -> onSelectModel(id, modelId) },
                onDismiss = onDismissModelSelector,
                enabled = connected || ready,
                modelExtra = footer,
                onOpenSessionSettings = acpSettings?.let { target -> { onOpenAcpSessionSettings(target) } },
                refreshLabel = if (action == AcpModelPickerAction.LOAD_DRAFT) stringResource(R.string.acp_start_model_load) else null,
                emptyMessage = if (awaitingSessionModels) stringResource(
                    if (controls?.connection == AgentConnection.CONNECTING) R.string.agclio_connection_connecting
                    else R.string.agclio_connection_disconnected
                ) else when (draft?.phase) {
                    AcpDraftModelsPhase.FAILED -> stringResource(R.string.acp_start_model_load_failed)
                    AcpDraftModelsPhase.UNSUPPORTED -> stringResource(R.string.acp_start_model_unsupported)
                    else -> if (currentConv.sessionId.isBlank() && action == AcpModelPickerAction.NONE &&
                        controls?.connection != AgentConnection.CONNECTING && !connected
                    ) stringResource(R.string.acp_start_model_unsupported) else null
                },
            )
        }
    } else if (showModelSelector && isClaudeChat) {
        ai.antigem.ui.claude.ClaudeModelSheet(claudeBackend, claudeAccount, onDismissModelSelector)
    } else if (showModelSelector && isCodexChat) {
        ai.antigem.ui.codex.CodexModelSheet(
            codexBackend,
            onOpenSettings = onOpenCodexSettings,
            onDismiss = onDismissModelSelector
        )
    } else if (showModelSelector && isOpenCodeChat) {
        ai.antigem.ui.opencode.OpenCodeModelSheet(
            openCodeBackend,
            onOpenSettings = onOpenOpenCodeProviders,
            onDismiss = onDismissModelSelector
        )
    } else if (showModelSelector && isDshChat && dshBackend != null) {
        ai.antigem.ui.dsh.DshModelSheet(
            backend = dshBackend,
            onOpenSettings = onOpenDshSettings,
            onDismiss = onDismissModelSelector
        )
    } else if (isPaseoChat && showModelSelector) {
        val paseoProviders by paseoBackend.providers.collectAsStateWithLifecycle()
        val paseoProfiles by paseoBackend.profiles.collectAsStateWithLifecycle()
        val paseoConfig by paseoBackend.connectionConfig.collectAsStateWithLifecycle()
        val paseoSelection = paseoConfig.selection
        val providerId = currentConv?.paseoProvider
        PaseoModelSelectorSheet(
            providers = paseoProviders.filter { it.id == providerId },
            profiles = paseoProfiles.filter { isPaseoDraftId(currentConv?.id) && it.provider == providerId },
            selection = paseoSelection,
            activeProviderId = providerId,
            activeModelId = selectedModelId.takeIf(String::isNotBlank) ?: paseoSelection.model.takeIf { isPaseoDraftId(currentConv?.id) },
            draft = isPaseoDraftId(currentConv?.id),
            onSelectProviderModel = { providerId, modelId ->
                paseoBackend.selectPaseoProvider(providerId, modelId)
            },
            onSelectProfile = { profile ->
                paseoBackend.setDefaultPaseoSelection(profile.provider,
                    profile.model?.takeIf(String::isNotBlank) ?: selectedModelId.takeIf(String::isNotBlank)
                        ?: paseoSelection.model.takeIf { paseoSelection.provider == profile.provider }, profile.id)
            },
            onRefreshProviders = { paseoBackend.refreshProviders() },
            onOpenSettings = onOpenPaseoSettings,
            onDismiss = onDismissModelSelector
        )
    } else if (showModelSelector && !isPaseoChat) {
        ModelSelectorBottomSheet(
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
