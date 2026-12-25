package ai.antigem.ui.chat

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.theme.DsPopupTriggerState
import ai.antigem.core.resources.R
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QuotaSummaryResponse
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Stable
internal class ChatScreenDialogState(
    settingsRequestState: MutableState<ChatSettingsRequest?>,
    private val showArtifactsDrawerState: MutableState<Boolean>,
    private val artifactsDrawerSessionState: MutableState<Any>,
    showClaudeLoginState: MutableState<Boolean>,
    showClaudeUsageState: MutableState<Boolean>,
    showModelSelectorState: MutableState<Boolean>,
    showAccountsDialogState: MutableState<Boolean>,
    showPaseoWorkspaceDialogState: MutableState<Boolean>,
    showLocalServerOutputDialogState: MutableState<Boolean>,
    showProjectPickerDialogState: MutableState<Boolean>,
    projectContextWorkspaceState: MutableState<String?>,
    showGitCloneDialogState: MutableState<Boolean>,
    showWorkspaceFolderBrowserDialogState: MutableState<Boolean>,
    showCloudProjectsState: MutableState<Boolean>,
    showCloudCreateState: MutableState<Boolean>,
    showCloudPreviewState: MutableState<Boolean>,
    cloudPreviewInAppState: MutableState<Pair<String, Int>?>,
    paseoDelegateParentState: MutableState<String?>,
    showRawPayloadDialogState: MutableState<String?>,
    showSessionStatsState: MutableState<Boolean>,
    telemetryFocusMessageState: MutableState<ChatMessage?>,
    nativeChildrenConversationState: MutableState<String?>,
    nativeLiveChildIdState: MutableState<String?>,
    showCodexGoalState: MutableState<Boolean>,
    showCodexBackgroundTerminalsState: MutableState<Boolean>,
    showAttachmentSelectorState: MutableState<Boolean>,
    showDshSessionRefDialogState: MutableState<Boolean>,
    showDshTrajectoryDialogState: MutableState<Boolean>,
    showDshGoalDialogState: MutableState<Boolean>,
    attachmentAnchorState: MutableState<androidx.compose.ui.unit.IntRect?>,
    val attachmentMenuTrigger: DsPopupTriggerState,
    showAttachFromFilesState: MutableState<Boolean>,
    showStopConfirmDialogState: MutableState<Boolean>,
    pendingMessageActionState: MutableState<PendingMessageAction?>,
    restoreSheetForState: MutableState<Pair<ChatMessage, ai.antigem.data.checkpoint.CheckpointSummary>?>,
    activeMarkdownDocState: MutableState<Pair<String, String>?>,
    activeFileDetailsPathState: MutableState<String?>,
) {
    var settingsRequest by settingsRequestState
    var showArtifactsDrawer: Boolean
        get() = showArtifactsDrawerState.value
        set(value) {
            if (value && !showArtifactsDrawerState.value) artifactsDrawerSessionState.value = Any()
            showArtifactsDrawerState.value = value
        }
    val artifactsDrawerSession: Any?
        get() = artifactsDrawerSessionState.value.takeIf { showArtifactsDrawer }
    var showClaudeLogin by showClaudeLoginState
    var showClaudeUsage by showClaudeUsageState
    var showModelSelector by showModelSelectorState
    var showAccountsDialog by showAccountsDialogState
    var showPaseoWorkspaceDialog by showPaseoWorkspaceDialogState
    var showLocalServerOutputDialog by showLocalServerOutputDialogState
    var showProjectPickerDialog by showProjectPickerDialogState
    var projectContextWorkspace by projectContextWorkspaceState
    var showGitCloneDialog by showGitCloneDialogState
    var showWorkspaceFolderBrowserDialog by showWorkspaceFolderBrowserDialogState
    var showCloudProjects by showCloudProjectsState
    var showCloudCreate by showCloudCreateState
    var showCloudPreview by showCloudPreviewState
    var cloudPreviewInApp by cloudPreviewInAppState
    var paseoDelegateParent by paseoDelegateParentState
    var showRawPayloadDialog by showRawPayloadDialogState
    var showSessionStats by showSessionStatsState
    var telemetryFocusMessage by telemetryFocusMessageState
    var nativeChildrenConversation by nativeChildrenConversationState
    var nativeLiveChildId by nativeLiveChildIdState
    var showCodexGoal by showCodexGoalState
    var showCodexBackgroundTerminals by showCodexBackgroundTerminalsState
    var showAttachmentSelector by showAttachmentSelectorState
    var showDshSessionRefDialog by showDshSessionRefDialogState
    var showDshTrajectoryDialog by showDshTrajectoryDialogState
    var showDshGoalDialog by showDshGoalDialogState
    var attachmentAnchor by attachmentAnchorState
    var showAttachFromFiles by showAttachFromFilesState
    var showStopConfirmDialog by showStopConfirmDialogState
    var pendingMessageAction by pendingMessageActionState
    var restoreSheetFor by restoreSheetForState
    var activeMarkdownDoc by activeMarkdownDocState
    var activeFileDetailsPath by activeFileDetailsPathState
}

@Composable
internal fun rememberChatScreenDialogState(
    currentConv: Conversation?,
    newChatAgent: AgentKind,
    findConversation: (String) -> Conversation?,
): ChatScreenDialogState {
    val settingsRequestState = rememberSaveable(stateSaver = chatSettingsRequestSaver(findConversation)) {
        mutableStateOf<ChatSettingsRequest?>(null)
    }
    val showArtifactsDrawerState = rememberSaveable { mutableStateOf(false) }
    val artifactsDrawerSessionState = remember { mutableStateOf(Any()) }
    val showClaudeLoginState = remember { mutableStateOf(false) }
    val showClaudeUsageState = remember { mutableStateOf(false) }
    val showModelSelectorState = remember(currentConv?.id, currentConv?.acpProvider,
        currentConv?.paseoProvider, currentConv?.agent ?: newChatAgent) {
        mutableStateOf(false)
    }
    val showAccountsDialogState = remember { mutableStateOf(false) }
    val showPaseoWorkspaceDialogState = rememberSaveable { mutableStateOf(false) }
    val showLocalServerOutputDialogState = remember { mutableStateOf(false) }
    val showProjectPickerDialogState = remember { mutableStateOf(false) }
    val projectContextWorkspaceState = remember { mutableStateOf<String?>(null) }
    val showGitCloneDialogState = remember { mutableStateOf(false) }
    val showWorkspaceFolderBrowserDialogState = remember { mutableStateOf(false) }
    val showCloudProjectsState = remember { mutableStateOf(false) }
    val showCloudCreateState = remember { mutableStateOf(false) }
    val showCloudPreviewState = remember { mutableStateOf(false) }
    val cloudPreviewInAppState = remember { mutableStateOf<Pair<String, Int>?>(null) }
    val paseoDelegateParentState = remember { mutableStateOf<String?>(null) }
    val showRawPayloadDialogState = remember(currentConv?.id) { mutableStateOf<String?>(null) }
    val showSessionStatsState = remember(currentConv?.id, newChatAgent) { mutableStateOf(false) }
    val telemetryFocusMessageState = remember(currentConv?.id, newChatAgent) { mutableStateOf<ChatMessage?>(null) }
    val nativeChildrenConversationState = remember(currentConv?.id) { mutableStateOf<String?>(null) }
    val nativeLiveChildIdState = remember(currentConv?.id) { mutableStateOf<String?>(null) }
    val showCodexGoalState = remember(currentConv?.id) { mutableStateOf(false) }
    val showCodexBackgroundTerminalsState = remember(currentConv?.id) { mutableStateOf(false) }
    val showAttachmentSelectorState = remember(currentConv?.id) { mutableStateOf(false) }
    val showDshSessionRefDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val showDshTrajectoryDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val showDshGoalDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val attachmentAnchorState = remember { mutableStateOf<androidx.compose.ui.unit.IntRect?>(null) }
    val showAttachFromFilesState = remember(currentConv?.id) { mutableStateOf(false) }
    val showStopConfirmDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val pendingMessageActionState = remember(currentConv?.id) { mutableStateOf<PendingMessageAction?>(null) }
    val restoreSheetForState = remember(currentConv?.id, currentConv?.workspaceUri, currentConv?.agent) {
        mutableStateOf<Pair<ChatMessage, ai.antigem.data.checkpoint.CheckpointSummary>?>(null)
    }
    val activeMarkdownDocState = remember { mutableStateOf<Pair<String, String>?>(null) }
    val activeFileDetailsPathState = remember { mutableStateOf<String?>(null) }

    return ChatScreenDialogState(
        settingsRequestState = settingsRequestState,
        showArtifactsDrawerState = showArtifactsDrawerState,
        artifactsDrawerSessionState = artifactsDrawerSessionState,
        showClaudeLoginState = showClaudeLoginState,
        showClaudeUsageState = showClaudeUsageState,
        showModelSelectorState = showModelSelectorState,
        showAccountsDialogState = showAccountsDialogState,
        showPaseoWorkspaceDialogState = showPaseoWorkspaceDialogState,
        showLocalServerOutputDialogState = showLocalServerOutputDialogState,
        showProjectPickerDialogState = showProjectPickerDialogState,
        projectContextWorkspaceState = projectContextWorkspaceState,
        showGitCloneDialogState = showGitCloneDialogState,
        showWorkspaceFolderBrowserDialogState = showWorkspaceFolderBrowserDialogState,
        showCloudProjectsState = showCloudProjectsState,
        showCloudCreateState = showCloudCreateState,
        showCloudPreviewState = showCloudPreviewState,
        cloudPreviewInAppState = cloudPreviewInAppState,
        paseoDelegateParentState = paseoDelegateParentState,
        showRawPayloadDialogState = showRawPayloadDialogState,
        showSessionStatsState = showSessionStatsState,
        telemetryFocusMessageState = telemetryFocusMessageState,
        nativeChildrenConversationState = nativeChildrenConversationState,
        nativeLiveChildIdState = nativeLiveChildIdState,
        showCodexGoalState = showCodexGoalState,
        showCodexBackgroundTerminalsState = showCodexBackgroundTerminalsState,
        showAttachmentSelectorState = showAttachmentSelectorState,
        showDshSessionRefDialogState = showDshSessionRefDialogState,
        showDshTrajectoryDialogState = showDshTrajectoryDialogState,
        showDshGoalDialogState = showDshGoalDialogState,
        attachmentAnchorState = attachmentAnchorState,
        attachmentMenuTrigger = rememberDsPopupTriggerState(),
        showAttachFromFilesState = showAttachFromFilesState,
        showStopConfirmDialogState = showStopConfirmDialogState,
        pendingMessageActionState = pendingMessageActionState,
        restoreSheetForState = restoreSheetForState,
        activeMarkdownDocState = activeMarkdownDocState,
        activeFileDetailsPathState = activeFileDetailsPathState,
    )
}

internal class ChatScreenCommandHandlers(
    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand) -> Unit,
    val handleClaudeCommand: (ai.antigem.data.agent.claude.ClaudeAppCommand) -> Unit,
    val openAgyConfig: (Boolean, ai.antigem.ui.settings.SettingsSection) -> Unit,
)

internal fun chatScreenCommandHandlers(
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    mode: ChatAgentMode,
    statuses: ChatAgentStatuses,
    dialogs: ChatScreenDialogState,
): ChatScreenCommandHandlers = ChatScreenCommandHandlers(
    handleCodexCommand = { cmd ->
        when (cmd) {
            ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.MODEL_PICKER -> dialogs.showModelSelector = true
            ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.GOAL -> dialogs.showCodexGoal = true
            ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.SUBAGENTS -> {
                dialogs.nativeLiveChildId = null
                dialogs.nativeChildrenConversation = currentConv?.id
            }
            ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.BACKGROUND_TERMINALS -> dialogs.showCodexBackgroundTerminals = true
            ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.SETTINGS ->
                dialogs.settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.CODEX)
            ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.MCP -> {
                dialogs.settingsRequest = ChatSettingsRequest(
                    codexPage = ai.antigem.ui.codex.CodexSettingsPage.MCP,
                    codexMcpThreadId = currentConv?.id?.takeIf { mode.isCodex && !it.startsWith("codex-new-") && currentConv?.isCloud != true }
                )
            }
            ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.NEW_CHAT -> viewModel.startNewChat(AgentKind.CODEX)
        }
    },
    handleClaudeCommand = { cmd ->
        when (cmd) {
            ai.antigem.data.agent.claude.ClaudeAppCommand.Usage -> dialogs.showClaudeUsage = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.Context -> {
                dialogs.telemetryFocusMessage = null
                dialogs.showSessionStats = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.ModelPicker -> dialogs.showModelSelector = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp -> {
                dialogs.settingsRequest = ChatSettingsRequest(
                    claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.MCP,
                    claudeMcpConversation = currentConv?.takeIf { mode.isClaude }
                )
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Settings -> statuses.openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.DEFAULTS)
            ai.antigem.data.agent.claude.ClaudeAppCommand.Permissions -> statuses.openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.PERMISSIONS)
            ai.antigem.data.agent.claude.ClaudeAppCommand.Plugins -> statuses.openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.PLUGINS)
            ai.antigem.data.agent.claude.ClaudeAppCommand.Skills -> statuses.openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.SKILLS)
            ai.antigem.data.agent.claude.ClaudeAppCommand.Memory -> statuses.openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.MEMORY)
            ai.antigem.data.agent.claude.ClaudeAppCommand.Account -> statuses.openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT)
            ai.antigem.data.agent.claude.ClaudeAppCommand.NewChat -> viewModel.startNewChat(AgentKind.CLAUDE)
            is ai.antigem.data.agent.claude.ClaudeAppCommand.Done -> AppToastHelper.showToast(cmd.message, ChatToastType.INFO)
        }
    },
    openAgyConfig = { useAcp, section ->
        if (useAcp && currentConv?.sessionId?.isNotBlank() == true) {
            AppToastHelper.showToast("AGY 会话所属运行环境尚未读取。", ChatToastType.INFO)
        } else {
            dialogs.settingsRequest = ChatSettingsRequest(
                section = section,
                agyUseAcp = useAcp,
                agyConfigRuntimeId = null,
                agyConfigWorkspace = currentConv?.workspaceUri.takeIf { useAcp },
            )
        }
    },
)

@Composable
internal fun BoxScope.ChatScreenDialogsHost(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    currentConv: Conversation?,
    conversations: List<Conversation>,
    messages: List<ChatMessage>,
    artifacts: List<ArtifactSnapshot>,
    mode: ChatAgentMode,
    statuses: ChatAgentStatuses,
    dialogs: ChatScreenDialogState,
    commands: ChatScreenCommandHandlers,
    draftState: ChatDraftState,
    scrollState: ChatListScrollState,
    linkHandlers: ChatLinkHandlers,
    attachmentActions: ChatAttachmentActions,
    backendControls: ai.antigem.data.agent.AgentChatControls?,
    selectedModelId: String,
    enabledModels: List<AiModel>,
    quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse?,
    isRefreshingModels: Boolean,
    isVisible: Boolean,
    isReadOnlyChat: Boolean,
    isActivelyRunning: Boolean,
    paseoConnected: Boolean,
    onOpenAcpSessionSettings: (AcpSessionSettingsTarget) -> Unit,
    canOpenCodexSessionActions: Boolean,
    onOpenNativeReview: (() -> Unit)? = null,
    onOpenBackgroundTerminals: (() -> Unit)? = null,
    cloudEnabled: Boolean,
    cloudProjects: List<ai.antigem.data.session.AgyCloudProjectV2>,
    usedProjects: List<ProjectItem>,
    messageCheckpoints: Map<String, ai.antigem.data.checkpoint.CheckpointSummary>,
    composerWidthPx: Int,
    onNavigateToIde: () -> Unit,
    onNavigateToTerminal: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val externalSheetDeps = remember(viewModel) { viewModel.externalSheetDeps() }
    val density = LocalDensity.current
    val dshTrajectory by viewModel.focusedDshTrajectory.collectAsStateWithLifecycle()

    ChatCloudDialogsHost(
        currentConv = currentConv,
        messages = messages,
        showCloudProjects = dialogs.showCloudProjects,
        showCloudCreate = dialogs.showCloudCreate,
        onDismissCloudProjects = { dialogs.showCloudProjects = false; dialogs.showCloudCreate = false },
        onStartChatInCloudProject = viewModel::startCloudChat,
        showCloudPreview = dialogs.showCloudPreview,
        onDismissCloudPreview = { dialogs.showCloudPreview = false },
        cloudPreviewInApp = dialogs.cloudPreviewInApp,
        onOpenCloudPreviewInApp = { dialogs.cloudPreviewInApp = it },
        onDismissCloudPreviewInApp = { dialogs.cloudPreviewInApp = null },
    )
    ChatBoundActionDialogs(viewModel, onUserSentMessage = scrollState.onUserSentMessage)
    dialogs.projectContextWorkspace?.let { workspace ->
        ai.antigem.ui.settings.ProjectContextSheet(
            workspace = workspace,
            onDismiss = { dialogs.projectContextWorkspace = null }
        )
    }
    CompositionLocalProvider(
        ai.antigem.ui.components.LocalChatComposerWidth provides
            composerWidthPx.takeIf { it > 0 }?.let { with(density) { it.toDp() } }
    ) {
        ChatModelSheetsHost(
            currentConv = currentConv,
            routedControls = backendControls,
            acpDraftModels = viewModel.acpDraftModels,
            isClaudeChat = mode.isClaude,
            isCodexChat = mode.isCodex,
            isOpenCodeChat = mode.isOpenCode,
            isDshChat = mode.isDsh,
            isPaseoChat = mode.isPaseo,
            claudeBackend = externalSheetDeps.claudeBackend,
            claudeAccount = externalSheetDeps.claudeAccount,
            codexBackend = externalSheetDeps.codexBackend,
            openCodeBackend = externalSheetDeps.openCodeBackend,
            dshBackend = externalSheetDeps.dshBackend,
            onSelectPaseoProviderModel = viewModel::selectPaseoProvider,
            onSelectPaseoProfile = viewModel::setDefaultPaseoSelection,
            onRefreshPaseoProviders = viewModel::refreshPaseoProviders,
            paseoUiStateFlow = viewModel.paseoUiState,
            selectedModelId = selectedModelId,
            enabledModels = enabledModels,
            quotas = quotas,
            quotaSummary = quotaSummary,
            isRefreshingModels = isRefreshingModels,
            showModelSelector = dialogs.showModelSelector,
            onRefreshQuotas = { viewModel.refreshQuotas(force = true, showToastFeedback = false) },
            onSelectModel = viewModel::selectModelForConversation,
            onReconnectControls = viewModel::reconnectChatControls,
            onOpenCodexSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.CODEX) },
            onOpenOpenCodeProviders = { dialogs.settingsRequest = ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS) },
            onOpenDshSettings = {
                dialogs.settingsRequest = ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.DSH_PAGE,
                    dshPage = ai.antigem.ui.dsh.DshSettingsPage.ACCOUNT
                )
            },
            onOpenPaseoSettings = { dialogs.settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.PASEO) },
            onOpenAcpSessionSettings = onOpenAcpSessionSettings,
            onDismissModelSelector = { dialogs.showModelSelector = false }
        )
    }
    ChatSettingsOverlay(
        request = dialogs.settingsRequest,
        isVisible = isVisible,
        viewModel = viewModel,
        statuses = statuses,
        onNavigateToTerminal = onNavigateToTerminal,
        onDismiss = { dialogs.settingsRequest = null },
    )
    ChatClaudeDialogsHost(
        claudeAccount = externalSheetDeps.claudeAccount,
        claudeBackend = externalSheetDeps.claudeBackend,
        showLogin = dialogs.showClaudeLogin,
        onDismissLogin = { dialogs.showClaudeLogin = false },
        showUsage = dialogs.showClaudeUsage,
        onDismissUsage = { dialogs.showClaudeUsage = false }
    )
    if (statuses.isApplyingAgents) {
        ai.antigem.ui.agents.AgentsApplyingDialog()
    }
    ChatAccountsDialogHost(
        visible = dialogs.showAccountsDialog,
        viewModel = viewModel,
        statuses = statuses,
        drawerState = drawerState,
        onOpenSettings = { dialogs.settingsRequest = it },
        onDismiss = { dialogs.showAccountsDialog = false },
    )
    ChatCheckpointAndActionDialogsHost(
        viewModel = viewModel,
        currentConv = currentConv,
        mode = mode,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        newChatEmpty = messages.isEmpty(),
        messageCheckpoints = messageCheckpoints,
        restoreSheetFor = dialogs.restoreSheetFor,
        onSetRestoreSheetFor = { dialogs.restoreSheetFor = it },
        pendingMessageAction = dialogs.pendingMessageAction,
        onClearPendingMessageAction = { dialogs.pendingMessageAction = null },
        inputState = draftState.inputState,
        onUserSentMessage = scrollState.onUserSentMessage,
    )
    val openSkills = chatAppSkillAction(
        viewModel = viewModel,
        draftKey = draftState.activeConversationKey,
        selectedModelId = selectedModelId,
        interactive = isVisible && !isReadOnlyChat,
        onNativeCommands = {
            val draft = draftState.inputState.text.toString()
            if (findSlashTrigger(draft) == null) {
                val separator = if (draft.isEmpty() || draft.last().isWhitespace()) "" else " "
                draftState.inputState.setTextAndPlaceCursorAtEnd("$draft$separator/")
            }
            runCatching { scrollState.chatInputFocusRequester.requestFocus() }
        },
    )
    val acpSettings = if (dialogs.showAttachmentSelector && !isReadOnlyChat && !mode.isPaseo) {
        resolveAcpSessionSettingsTarget(currentConv, backendControls, advancedOnly = true)
    } else null
    ChatUtilityDialogsHost(
        viewModel = viewModel,
        currentConv = currentConv,
        conversations = conversations,
        messages = messages,
        artifacts = artifacts,
        isAgyChat = mode.isAgy,
        isPaseoChat = mode.isPaseo,
        cloudEnabled = cloudEnabled,
        cloudProjects = cloudProjects,
        usedProjects = usedProjects,
        showStopConfirmDialog = dialogs.showStopConfirmDialog,
        onDismissStopConfirm = { dialogs.showStopConfirmDialog = false },
        showLocalServerOutputDialog = dialogs.showLocalServerOutputDialog,
        onDismissLocalServerOutput = { dialogs.showLocalServerOutputDialog = false },
        showRawPayloadDialog = dialogs.showRawPayloadDialog,
        onDismissRawPayload = { dialogs.showRawPayloadDialog = null },
        showAttachmentSelector = dialogs.showAttachmentSelector,
        attachmentAnchor = dialogs.attachmentAnchor,
        attachmentMenuTrigger = dialogs.attachmentMenuTrigger,
        onDismissAttachmentSelector = { dialogs.showAttachmentSelector = false },
        onOpenSkills = openSkills,
        onOpenMcp = resolveOpenMcpAction(
            isReadOnlyChat = isReadOnlyChat,
            mode = mode,
            commands = commands,
            dialogs = dialogs,
            currentConv = currentConv,
            isAgyAcpChat = statuses.isAgyAcpChat,
        ),
        onOpenNativeCli = null,
        onOpenNativeChildren = if (!isReadOnlyChat && currentConv?.sessionId?.isNotBlank() == true &&
            currentConv?.isCloud != true && (mode.isCodex || mode.isAcp)) {
            { dialogs.nativeLiveChildId = null; dialogs.nativeChildrenConversation = currentConv?.id }
        } else null,
        onOpenSessionSettings = acpSettings?.let { target -> { onOpenAcpSessionSettings(target) } },
        onOpenCodexGoal = if (canOpenCodexSessionActions) {
            { commands.handleCodexCommand(ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.GOAL) }
        } else null,
        onOpenBackgroundTerminals = onOpenBackgroundTerminals,
        onOpenSessionChanges = onOpenNativeReview,
        onOpenAgyHooksRules = if (!isReadOnlyChat && !mode.isPaseo && !AuthPreferences.currentRemoteMode &&
            (mode.isAgy || statuses.isAgyAcpChat)) {
            { commands.openAgyConfig(statuses.isAgyAcpChat, if (statuses.isAgyAcpChat)
                ai.antigem.ui.settings.SettingsSection.SKILLS_PLUGINS else ai.antigem.ui.settings.SettingsSection.AGY_HOOKS_RULES) }
        } else null,
        onOpenAgyCliSettings = if (!isReadOnlyChat && !mode.isPaseo && !AuthPreferences.currentRemoteMode &&
            (mode.isAgy || statuses.isAgyAcpChat)) {
            { commands.openAgyConfig(statuses.isAgyAcpChat, if (statuses.isAgyAcpChat)
                ai.antigem.ui.settings.SettingsSection.COMMANDS else ai.antigem.ui.settings.SettingsSection.AGY_CLI_SETTINGS) }
        } else null,
        onOpenClaudeMemory = if (!isReadOnlyChat && !mode.isPaseo && mode.isClaude) {
            { commands.handleClaudeCommand(ai.antigem.data.agent.claude.ClaudeAppCommand.Memory) }
        } else null,
        onOpenClaudeHooks = if (!isReadOnlyChat && !mode.isPaseo && mode.isClaude) {
            { statuses.openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.HOOKS) }
        } else null,
        onOpenClaudePlugins = if (!isReadOnlyChat && !mode.isPaseo && mode.isClaude) {
            { commands.handleClaudeCommand(ai.antigem.data.agent.claude.ClaudeAppCommand.Plugins) }
        } else null,
        onDelegatePaseoTask = currentConv?.id?.takeIf {
            mode.isPaseo && paseoConnected && !isPaseoDraftId(it)
        }?.let { delegateId ->
            { dialogs.paseoDelegateParent = delegateId }
        },
        onOpenDshSessionRef = if (!isReadOnlyChat && (!AuthPreferences.isRemoteEndpoint() || mode.isDsh)) {
            { dialogs.showDshSessionRefDialog = true }
        } else null,
        onOpenDshTrajectory = if (mode.isDsh && !isReadOnlyChat && !dshTrajectory.isEmpty) {
            { dialogs.showDshTrajectoryDialog = true }
        } else null,
        onOpenDshGoal = if (mode.isDsh && !isReadOnlyChat) {
            { dialogs.showDshGoalDialog = true }
        } else null,
        showAttachFromFiles = dialogs.showAttachFromFiles,
        onOpenAttachFromFiles = { dialogs.showAttachFromFiles = true },
        onDismissAttachFromFiles = { dialogs.showAttachFromFiles = false },
        showProjectPickerDialog = dialogs.showProjectPickerDialog,
        onDismissProjectPicker = { dialogs.showProjectPickerDialog = false },
        onOpenProjectInstructions = { dialogs.projectContextWorkspace = it },
        showGitCloneDialog = dialogs.showGitCloneDialog,
        onOpenGitClone = { dialogs.showGitCloneDialog = true },
        onDismissGitClone = { dialogs.showGitCloneDialog = false },
        showWorkspaceFolderBrowserDialog = dialogs.showWorkspaceFolderBrowserDialog,
        onOpenWorkspaceFolderBrowser = { dialogs.showWorkspaceFolderBrowserDialog = true },
        onDismissWorkspaceFolderBrowser = { dialogs.showWorkspaceFolderBrowserDialog = false },
        artifactsDrawerSession = { dialogs.artifactsDrawerSession },
        onDismissArtifactsDrawer = { dialogs.showArtifactsDrawer = false },
        activeFileDetailsPath = dialogs.activeFileDetailsPath,
        onDismissFileDetails = { dialogs.activeFileDetailsPath = null },
        activeMarkdownDoc = dialogs.activeMarkdownDoc,
        onOpenMarkdownDoc = { dialogs.activeMarkdownDoc = it },
        onDismissMarkdownDoc = { dialogs.activeMarkdownDoc = null },
        onOpenCloudProjects = { dialogs.showCloudProjects = true },
        onOpenCloudCreate = { dialogs.showCloudCreate = true },
        fileLinkOpener = linkHandlers.fileLinkOpener,
        onTakePhotoClick = attachmentActions.onTakePhotoClick,
        onPickImage = attachmentActions.onPickImage,
        filePickerLauncher = attachmentActions.pickerLauncher,
        onNavigateToIde = onNavigateToIde
    )
    if (dialogs.showDshSessionRefDialog && !isReadOnlyChat) {
        val context = LocalContext.current
        UnifiedThreadReferenceDialog(
            onSearchDshCandidates = if (mode.isDsh) { q -> viewModel.dshSessionRefCandidates(q).getOrElse { emptyList() } } else null,
            currentConversationId = currentConv?.id,
            onSelectDshNativeMention = { mention ->
                dialogs.showDshSessionRefDialog = false
                draftState.inputState.edit {
                    val prefix = if (length > 0 && !asCharSequence().endsWith(" ")) " " else ""
                    append("$prefix$mention ")
                }
            },
            onAttachUnifiedThread = { thread ->
                dialogs.showDshSessionRefDialog = false
                scope.launch {
                    viewModel.attachThreadReference(
                        threadId = thread.id,
                        title = thread.title,
                        sourceAgent = thread.primaryAgent,
                    ).onSuccess {
                        val title = thread.title.ifBlank { context.getString(R.string.thread_history_fallback) }
                        AppToastHelper.showToast(
                            context.getString(R.string.thread_history_reference_attached, title),
                            ChatToastType.SUCCESS,
                        )
                    }.onFailure { err ->
                        AppToastHelper.showToast(
                            err.message ?: context.getString(R.string.thread_history_reference_failed),
                            ChatToastType.ERROR,
                        )
                    }
                }
            },
            onDismiss = { dialogs.showDshSessionRefDialog = false },
        )
    }
    if (dialogs.showDshTrajectoryDialog && mode.isDsh) {
        ai.antigem.ui.dsh.DshTrajectoryDialog(
            snapshot = dshTrajectory,
            onDismiss = { dialogs.showDshTrajectoryDialog = false }
        )
    }
    if (dialogs.showDshGoalDialog && mode.isDsh && !isReadOnlyChat) {
        val dshGoal by viewModel.dshGoalState.collectAsStateWithLifecycle()
        androidx.compose.runtime.LaunchedEffect(currentConv?.id) { viewModel.refreshDshGoal() }
        ai.antigem.ui.dsh.DshGoalDialog(
            goal = dshGoal,
            onEditGoal = viewModel::editDshGoal,
            onPauseGoal = viewModel::pauseDshGoal,
            onResumeGoal = viewModel::resumeDshGoal,
            onClearGoal = viewModel::clearDshGoal,
            onDismiss = { dialogs.showDshGoalDialog = false }
        )
    }
}

internal fun resolveOpenMcpAction(
    isReadOnlyChat: Boolean,
    mode: ChatAgentMode,
    commands: ChatScreenCommandHandlers,
    dialogs: ChatScreenDialogState,
    currentConv: Conversation?,
    isAgyAcpChat: Boolean,
): (() -> Unit)? = when {
    isReadOnlyChat || mode.isPaseo -> null
    mode.isClaude -> { { commands.handleClaudeCommand(ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp) } }
    mode.isCodex -> { { commands.handleCodexCommand(ai.antigem.data.agent.codex.CodexSessionFacade.AppCommand.MCP) } }
    mode.isOpenCode -> { {
        dialogs.settingsRequest = ChatSettingsRequest(
            openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.MCP,
            openCodeMcpConversation = currentConv
        )
    } }
    mode.isDsh -> { {
        dialogs.settingsRequest = ChatSettingsRequest(
            dshPage = ai.antigem.ui.dsh.DshSettingsPage.MCP
        )
    } }
    mode.isAgy || (isAgyAcpChat && !AuthPreferences.currentRemoteMode) -> { {
        commands.openAgyConfig(isAgyAcpChat, ai.antigem.ui.settings.SettingsSection.MCP)
    } }
    else -> null
}
