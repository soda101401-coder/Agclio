package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeChatBackend
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.paseo.PaseoAgentSettings
import ai.antigem.data.agent.paseo.PaseoChatBackend
import ai.antigem.data.agent.paseo.PaseoChatUsage
import ai.antigem.data.agent.paseo.PaseoWorkspace
import ai.antigem.domain.model.QuotaSummaryResponse
import ai.antigem.domain.model.ThinkingPreference
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelQuota
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.models.ModelSelectorBottomSheet
import ai.antigem.ui.models.ThinkingSelectorBottomSheet
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Paseo-specific dialogs (workspace info, usage, and child task delegation).
 * Reads workspaces, providers, and profiles directly from [PaseoChatBackend].
 */
@Composable
internal fun ChatPaseoDialogsHost(
    paseoBackend: PaseoChatBackend,
    currentConv: Conversation?,
    isPaseoChat: Boolean,
    paseoDraft: Boolean,
    boundPaseoWorkspace: PaseoWorkspace?,
    conversationDirectory: String,
    paseoChatUsage: PaseoChatUsage?,
    showWorkspaceDialog: Boolean,
    onDismissWorkspaceDialog: () -> Unit,
    showUsageDialog: Boolean,
    onDismissUsageDialog: () -> Unit,
    delegateParentId: String?,
    onDismissDelegateDialog: () -> Unit
) {
    if (showWorkspaceDialog && isPaseoChat && !paseoDraft) {
        AlertDialog(
            onDismissRequest = onDismissWorkspaceDialog,
            title = { Text("Paseo 会话工作区") },
            text = {
                Column {
                    boundPaseoWorkspace?.let { Text(it.displayName) }
                    Text(conversationDirectory.ifBlank { "Daemon 未返回工作区目录。" })
                }
            },
            confirmButton = { TextButton(onClick = onDismissWorkspaceDialog) { Text("关闭") } }
        )
    }
    if (showUsageDialog) {
        paseoChatUsage?.let { usage -> PaseoUsageDialog(usage, onDismissUsageDialog) }
    }
    val delegationParent = currentConv?.takeIf { it.id == delegateParentId && it.paseo }
    if (delegationParent != null) {
        val paseoWorkspaces by paseoBackend.workspaces.collectAsState()
        val paseoProviders by paseoBackend.providers.collectAsState()
        val paseoProfiles by paseoBackend.profiles.collectAsState()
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
                    ?: error("工作区已不可用，请重新选择。")
                val profile = paseoProfiles.firstOrNull { it.id == draft.profileId }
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
    showCloudRunCommand: Boolean,
    onDismissCloudRunCommand: () -> Unit,
    onRunCloudCommand: (String) -> Unit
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
    if (showCloudRunCommand) {
        ai.antigem.ui.cloud.CloudRunCommandDialog(
            onRun = onRunCloudCommand,
            onDismiss = onDismissCloudRunCommand
        )
    }
}

/**
 * Agent-aware model, thinking, and Paseo approval selector sheets.
 */
@Composable
internal fun ChatModelAndThinkingSheetsHost(
    currentConv: Conversation?,
    isClaudeChat: Boolean,
    isCodexChat: Boolean,
    isOpenCodeChat: Boolean,
    isPaseoChat: Boolean,
    claudeBackend: ClaudeChatBackend,
    claudeAccount: ClaudeAccountManager,
    codexBackend: CodexChatBackend,
    openCodeBackend: OpenCodeChatBackend,
    paseoBackend: PaseoChatBackend,
    selectedModelId: String,
    enabledModels: List<AiModel>,
    quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse?,
    isRefreshingModels: Boolean,
    thinkingPref: ThinkingPreference,
    showModelSelector: Boolean,
    showThinkingSelector: Boolean,
    showPaseoApprovalSelector: Boolean,
    onRefreshQuotas: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectThinking: (ThinkingPreference) -> Unit,
    onOpenCodexSettings: () -> Unit,
    onOpenOpenCodeProviders: () -> Unit,
    onOpenPaseoSettings: () -> Unit,
    onDismissModelSelector: () -> Unit,
    onDismissThinkingSelector: () -> Unit,
    onDismissPaseoSheets: () -> Unit
) {
    if (isClaudeChat) ai.antigem.ui.claude.ClaudeProviderSwitchDialog(claudeBackend)

    if (showModelSelector && isClaudeChat) {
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
    } else if (isPaseoChat && (showModelSelector || showThinkingSelector || showPaseoApprovalSelector)) {
        val paseoProviders by paseoBackend.providers.collectAsState()
        val paseoProfiles by paseoBackend.profiles.collectAsState()
        val paseoConfig by paseoBackend.connectionConfig.collectAsState()
        val paseoSelection = paseoConfig.selection
        PaseoModelSelectorSheet(
            providers = paseoProviders,
            profiles = paseoProfiles,
            selection = paseoSelection,
            activeProviderId = currentConv?.paseoProvider,
            activeModelId = selectedModelId.takeIf(String::isNotBlank),
            draft = currentConv?.id?.startsWith("paseo-draft:") == true,
            initialSection = when {
                showPaseoApprovalSelector -> PaseoPickerSection.APPROVAL
                showThinkingSelector -> PaseoPickerSection.THINKING
                else -> PaseoPickerSection.MODEL
            },
            onSelectProviderModel = { providerId, modelId ->
                paseoBackend.selectPaseoProvider(providerId, modelId)
            },
            onSelectMode = { modeId -> paseoBackend.selectPaseoMode(modeId) },
            onSelectThinking = { thinkingId -> paseoBackend.selectPaseoThinking(thinkingId) },
            onSelectProfile = { profile ->
                paseoBackend.setDefaultPaseoSelection(profile.provider, profile.model, profile.id)
            },
            onRefreshProviders = { paseoBackend.refreshProviders() },
            onOpenSettings = onOpenPaseoSettings,
            onDismiss = onDismissPaseoSheets
        )
    } else if (showModelSelector && !isPaseoChat) {
        ModelSelectorBottomSheet(
            selectedModelId = selectedModelId,
            availableModels = enabledModels,
            quotas = quotas,
            quotaSummary = quotaSummary,
            isRefreshing = isRefreshingModels,
            onRefresh = onRefreshQuotas,
            onSelectModel = onSelectModel,
            onDismiss = onDismissModelSelector
        )
    }

    if (showThinkingSelector && !isPaseoChat) {
        ThinkingSelectorBottomSheet(
            currentPreference = thinkingPref,
            onPreferenceSelected = onSelectThinking,
            onDismiss = onDismissThinkingSelector
        )
    }
}

/**
 * Claude-specific dialogs (login, plan usage, context inspection).
 */
@Composable
internal fun ChatClaudeDialogsHost(
    claudeAccount: ClaudeAccountManager,
    claudeBackend: ClaudeChatBackend,
    showLogin: Boolean,
    onDismissLogin: () -> Unit,
    showUsage: Boolean,
    onDismissUsage: () -> Unit,
    showContext: Boolean,
    onDismissContext: () -> Unit
) {
    if (showLogin) {
        ai.antigem.ui.claude.ClaudeLoginDialog(claudeAccount, onDismissLogin)
    }
    if (showUsage) {
        ai.antigem.ui.claude.ClaudeUsageDialog(claudeAccount, claudeBackend, onDismissUsage)
    }
    if (showContext) {
        ai.antigem.ui.claude.ClaudeContextDialog(claudeBackend, onDismissContext)
    }
}
