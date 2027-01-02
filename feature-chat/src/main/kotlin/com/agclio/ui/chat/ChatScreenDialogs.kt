package com.agclio.ui.chat


import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.theme.DsPopupTriggerState
import com.agclio.core.resources.R
import com.agclio.data.daemon.ProjectItem
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ArtifactSnapshot
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ModelQuota
import com.agclio.domain.model.QuotaSummaryResponse
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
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
    showLocalServerOutputDialogState: MutableState<Boolean>,
    showProjectPickerDialogState: MutableState<Boolean>,
    projectContextWorkspaceState: MutableState<String?>,
    showGitCloneDialogState: MutableState<Boolean>,
    showWorkspaceFolderBrowserDialogState: MutableState<Boolean>,
    showCloudProjectsState: MutableState<Boolean>,
    showCloudCreateState: MutableState<Boolean>,
    showCloudPreviewState: MutableState<Boolean>,
    cloudPreviewInAppState: MutableState<Pair<String, Int>?>,
    showRawPayloadDialogState: MutableState<String?>,
    showSessionStatsState: MutableState<Boolean>,
    telemetryFocusMessageState: MutableState<ChatMessage?>,
    nativeChildrenConversationState: MutableState<String?>,
    nativeLiveChildIdState: MutableState<String?>,
    showCodexGoalState: MutableState<Boolean>,
    showCodexBackgroundTerminalsState: MutableState<Boolean>,
    showAttachmentSelectorState: MutableState<Boolean>,
    showTeamMentionState: MutableState<Boolean>,
    showDshSessionRefDialogState: MutableState<Boolean>,
    showDshTrajectoryDialogState: MutableState<Boolean>,
    showDshGoalDialogState: MutableState<Boolean>,
    internal val attachmentAnchorState: MutableState<androidx.compose.ui.unit.IntRect?>,
    val attachmentMenuTrigger: DsPopupTriggerState,
    showAttachFromFilesState: MutableState<Boolean>,
    showStopConfirmDialogState: MutableState<Boolean>,
    pendingMessageActionState: MutableState<PendingMessageAction?>,
    restoreSheetForState: MutableState<Pair<ChatMessage, com.agclio.data.checkpoint.CheckpointSummary>?>,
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
    var showLocalServerOutputDialog by showLocalServerOutputDialogState
    var showProjectPickerDialog by showProjectPickerDialogState
    var projectContextWorkspace by projectContextWorkspaceState
    var showGitCloneDialog by showGitCloneDialogState
    var showWorkspaceFolderBrowserDialog by showWorkspaceFolderBrowserDialogState
    var showCloudProjects by showCloudProjectsState
    var showCloudCreate by showCloudCreateState
    var showCloudPreview by showCloudPreviewState
    var cloudPreviewInApp by cloudPreviewInAppState
    var showRawPayloadDialog by showRawPayloadDialogState
    var showSessionStats by showSessionStatsState
    var telemetryFocusMessage by telemetryFocusMessageState
    var nativeChildrenConversation by nativeChildrenConversationState
    var nativeLiveChildId by nativeLiveChildIdState
    var showCodexGoal by showCodexGoalState
    var showCodexBackgroundTerminals by showCodexBackgroundTerminalsState
    var showAttachmentSelector by showAttachmentSelectorState
    var showTeamMention by showTeamMentionState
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
        currentConv?.agent ?: newChatAgent) {
        mutableStateOf(false)
    }
    val showAccountsDialogState = remember { mutableStateOf(false) }
    val showLocalServerOutputDialogState = remember { mutableStateOf(false) }
    val showProjectPickerDialogState = remember { mutableStateOf(false) }
    val projectContextWorkspaceState = remember { mutableStateOf<String?>(null) }
    val showGitCloneDialogState = remember { mutableStateOf(false) }
    val showWorkspaceFolderBrowserDialogState = remember { mutableStateOf(false) }
    val showCloudProjectsState = remember { mutableStateOf(false) }
    val showCloudCreateState = remember { mutableStateOf(false) }
    val showCloudPreviewState = remember { mutableStateOf(false) }
    val cloudPreviewInAppState = remember { mutableStateOf<Pair<String, Int>?>(null) }
    val showRawPayloadDialogState = remember(currentConv?.id) { mutableStateOf<String?>(null) }
    val showSessionStatsState = remember(currentConv?.id, newChatAgent) { mutableStateOf(false) }
    val telemetryFocusMessageState = remember(currentConv?.id, newChatAgent) { mutableStateOf<ChatMessage?>(null) }
    val nativeChildrenConversationState = remember(currentConv?.id) { mutableStateOf<String?>(null) }
    val nativeLiveChildIdState = remember(currentConv?.id) { mutableStateOf<String?>(null) }
    val showCodexGoalState = remember(currentConv?.id) { mutableStateOf(false) }
    val showCodexBackgroundTerminalsState = remember(currentConv?.id) { mutableStateOf(false) }
    val showAttachmentSelectorState = remember(currentConv?.id) { mutableStateOf(false) }
    val showTeamMentionState = remember(currentConv?.id) { mutableStateOf(false) }
    val showDshSessionRefDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val showDshTrajectoryDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val showDshGoalDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val attachmentAnchorState = remember { mutableStateOf<androidx.compose.ui.unit.IntRect?>(null) }
    val showAttachFromFilesState = remember(currentConv?.id) { mutableStateOf(false) }
    val showStopConfirmDialogState = remember(currentConv?.id) { mutableStateOf(false) }
    val pendingMessageActionState = remember(currentConv?.id) { mutableStateOf<PendingMessageAction?>(null) }
    val restoreSheetForState = remember(currentConv?.id, currentConv?.workspaceUri, currentConv?.agent) {
        mutableStateOf<Pair<ChatMessage, com.agclio.data.checkpoint.CheckpointSummary>?>(null)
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
        showLocalServerOutputDialogState = showLocalServerOutputDialogState,
        showProjectPickerDialogState = showProjectPickerDialogState,
        projectContextWorkspaceState = projectContextWorkspaceState,
        showGitCloneDialogState = showGitCloneDialogState,
        showWorkspaceFolderBrowserDialogState = showWorkspaceFolderBrowserDialogState,
        showCloudProjectsState = showCloudProjectsState,
        showCloudCreateState = showCloudCreateState,
        showCloudPreviewState = showCloudPreviewState,
        cloudPreviewInAppState = cloudPreviewInAppState,
        showRawPayloadDialogState = showRawPayloadDialogState,
        showSessionStatsState = showSessionStatsState,
        telemetryFocusMessageState = telemetryFocusMessageState,
        nativeChildrenConversationState = nativeChildrenConversationState,
        nativeLiveChildIdState = nativeLiveChildIdState,
        showCodexGoalState = showCodexGoalState,
        showCodexBackgroundTerminalsState = showCodexBackgroundTerminalsState,
        showAttachmentSelectorState = showAttachmentSelectorState,
        showTeamMentionState = showTeamMentionState,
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
    val handleCodexCommand: (com.agclio.data.agent.codex.CodexSessionFacade.AppCommand) -> Unit,
    val handleClaudeCommand: (com.agclio.data.agent.claude.ClaudeAppCommand) -> Unit,
    val openAgyConfig: (Boolean, com.agclio.ui.settings.SettingsSection) -> Unit,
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
            com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.MODEL_PICKER -> dialogs.showModelSelector = true
            com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.GOAL -> dialogs.showCodexGoal = true
            com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.SUBAGENTS -> {
                dialogs.nativeLiveChildId = null
                dialogs.nativeChildrenConversation = currentConv?.id
            }
            com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.BACKGROUND_TERMINALS -> dialogs.showCodexBackgroundTerminals = true
            com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.SETTINGS ->
                dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.CODEX)
            com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.MCP ->
                dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.SHARED_MCP)
            com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.NEW_CHAT -> viewModel.startNewChat(AgentKind.CODEX)
        }
    },
    handleClaudeCommand = { cmd ->
        when (cmd) {
            com.agclio.data.agent.claude.ClaudeAppCommand.Usage -> dialogs.showClaudeUsage = true
            com.agclio.data.agent.claude.ClaudeAppCommand.Context -> {
                dialogs.telemetryFocusMessage = null
                dialogs.showSessionStats = true
            }
            com.agclio.data.agent.claude.ClaudeAppCommand.ModelPicker -> dialogs.showModelSelector = true
            com.agclio.data.agent.claude.ClaudeAppCommand.Mcp ->
                dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.SHARED_MCP)
            com.agclio.data.agent.claude.ClaudeAppCommand.Settings -> statuses.openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.DEFAULTS)
            com.agclio.data.agent.claude.ClaudeAppCommand.Permissions -> statuses.openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.PERMISSIONS)
            com.agclio.data.agent.claude.ClaudeAppCommand.Plugins -> statuses.openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.PLUGINS)
            com.agclio.data.agent.claude.ClaudeAppCommand.Skills -> statuses.openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.SKILLS)
            com.agclio.data.agent.claude.ClaudeAppCommand.Memory -> statuses.openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.MEMORY)
            com.agclio.data.agent.claude.ClaudeAppCommand.Account -> statuses.openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.ACCOUNT)
            com.agclio.data.agent.claude.ClaudeAppCommand.NewChat -> viewModel.startNewChat(AgentKind.CLAUDE)
            is com.agclio.data.agent.claude.ClaudeAppCommand.Done -> AppToastHelper.showToast(cmd.message, ChatToastType.INFO)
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
    backendControls: com.agclio.data.agent.AgentChatControls?,
    selectedModelId: String,
    enabledModels: List<AiModel>,
    quotas: List<ModelQuota>,
    quotaSummary: QuotaSummaryResponse?,
    isRefreshingModels: Boolean,
    isVisible: Boolean,
    isReadOnlyChat: Boolean,
    isActivelyRunning: Boolean,
    onOpenAcpSessionSettings: (AcpSessionSettingsTarget) -> Unit,
    canOpenCodexSessionActions: Boolean,
    onNavigateToVideo: (() -> Unit)? = null,
    onOpenNativeReview: (() -> Unit)? = null,
    onOpenBackgroundTerminals: (() -> Unit)? = null,
    cloudEnabled: Boolean,
    cloudProjects: List<com.agclio.data.session.AgyCloudProjectV2>,
    usedProjects: List<ProjectItem>,
    messageCheckpoints: Map<String, com.agclio.data.checkpoint.CheckpointSummary>,
    composerWidthPx: Int,
    onNavigateToIde: () -> Unit,
    onNavigateToTerminal: () -> Unit,
    onAskAgentToSchedule: () -> Unit,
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
        com.agclio.ui.settings.ProjectContextSheet(
            workspace = workspace,
            onDismiss = { dialogs.projectContextWorkspace = null }
        )
    }
    CompositionLocalProvider(
        com.agclio.ui.components.LocalChatComposerWidth provides
            composerWidthPx.takeIf { it > 0 }?.let { with(density) { it.toDp() } }
    ) {
        ChatModelSheetsHost(
            currentConv = currentConv,
            routedControls = backendControls,
            draftAcpControls = if (dialogs.showModelSelector && currentConv?.acpProvider != null && currentConv.sessionId.isBlank()) {
                rememberDraftQuickPanelControls(viewModel, currentConv, selectedModelId, statuses.focusedRustAuth,
                    com.agclio.data.session.ProviderId.ACP, hasNativeOptions = false)
            } else null,
            isClaudeChat = mode.isClaude,
            isCodexChat = mode.isCodex,
            isOpenCodeChat = mode.isOpenCode,
            isDshChat = mode.isDsh,
            claudeBackend = externalSheetDeps.claudeBackend,
            claudeAccount = externalSheetDeps.claudeAccount,
            codexBackend = externalSheetDeps.codexBackend,
            openCodeBackend = externalSheetDeps.openCodeBackend,
            dshBackend = externalSheetDeps.dshBackend,
            selectedModelId = selectedModelId,
            enabledModels = enabledModels,
            quotas = quotas,
            quotaSummary = quotaSummary,
            isRefreshingModels = isRefreshingModels,
            showModelSelector = dialogs.showModelSelector,
            onRefreshQuotas = { viewModel.refreshQuotas(force = true, showToastFeedback = false) },
            onSelectModel = viewModel::selectModelForConversation,
            onReconnectControls = viewModel::reconnectChatControls,
            tools = if (dialogs.showModelSelector) rememberModelChoiceTools(
                viewModel, currentConv, mode, selectedModelId, statuses.focusedRustAuth, backendControls,
                onOpenSettings = { dialogs.settingsRequest = it },
                onOpenSessionSettings = onOpenAcpSessionSettings,
            ) else null,
            onDismissModelSelector = { dialogs.showModelSelector = false }
        )
    }
    ChatSettingsOverlay(
        request = dialogs.settingsRequest,
        isVisible = isVisible,
        viewModel = viewModel,
        statuses = statuses,
        onNavigateToTerminal = onNavigateToTerminal,
        onAskAgentToSchedule = onAskAgentToSchedule,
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
    val turnActionsVisible = isVisible && !isReadOnlyChat && dialogs.settingsRequest == null && drawerState.isClosed
    val retainTurn = rememberChatBackgroundMenuAction(
        viewModel, currentConv, selectedModelId, turnActionsVisible, dialogs.showAttachmentSelector,
    )
    val runningControls = if (dialogs.showAttachmentSelector && turnActionsVisible && isActivelyRunning) {
        (backendControls ?: viewModel.unifiedComposerControls.collectAsStateWithLifecycle().value)
            ?.takeIf { it.conversationId == currentConv?.id && it.canSend && it.canQueue && it.canSteer }
    } else null
    ChatUtilityDialogsHost(
        viewModel = viewModel,
        currentConv = currentConv,
        conversations = conversations,
        messages = messages,
        artifacts = artifacts,
        isAgyChat = mode.isAgy,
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
        attachmentAnchorState = dialogs.attachmentAnchorState,
        attachmentMenuTrigger = dialogs.attachmentMenuTrigger,
        onDismissAttachmentSelector = { dialogs.showAttachmentSelector = false },
        onOpenVideoStudio = onNavigateToVideo,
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
        onOpenTeamDispatch = if (canUseChatTeamMention(currentConv, isReadOnlyChat, AuthPreferences.isRemoteEndpoint())) {
            { dialogs.showTeamMention = true }
        } else null,
        onRetainTurn = retainTurn,
        deliveryMode = runningControls?.let { viewModel.busyDeliveryMode.collectAsStateWithLifecycle().value },
        onDeliveryMode = viewModel::setBusyDeliveryMode,
        onOpenCodexGoal = if (canOpenCodexSessionActions) {
            { commands.handleCodexCommand(com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.GOAL) }
        } else null,
        onOpenBackgroundTerminals = onOpenBackgroundTerminals,
        onOpenSessionChanges = onOpenNativeReview,
        onOpenAgyHooksRules = if (!isReadOnlyChat && !AuthPreferences.currentRemoteMode &&
            (mode.isAgy || statuses.isAgyAcpChat)) {
            { commands.openAgyConfig(statuses.isAgyAcpChat, if (statuses.isAgyAcpChat)
                com.agclio.ui.settings.SettingsSection.SKILLS_PLUGINS else com.agclio.ui.settings.SettingsSection.AGY_HOOKS_RULES) }
        } else null,
        onOpenAgyCliSettings = if (!isReadOnlyChat && !AuthPreferences.currentRemoteMode &&
            (mode.isAgy || statuses.isAgyAcpChat)) {
            { commands.openAgyConfig(statuses.isAgyAcpChat, if (statuses.isAgyAcpChat)
                com.agclio.ui.settings.SettingsSection.COMMANDS else com.agclio.ui.settings.SettingsSection.AGY_CLI_SETTINGS) }
        } else null,
        onOpenClaudeMemory = if (!isReadOnlyChat && mode.isClaude) {
            { commands.handleClaudeCommand(com.agclio.data.agent.claude.ClaudeAppCommand.Memory) }
        } else null,
        onOpenClaudeHooks = if (!isReadOnlyChat && mode.isClaude) {
            { statuses.openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.HOOKS) }
        } else null,
        onOpenClaudePlugins = if (!isReadOnlyChat && mode.isClaude) {
            { commands.handleClaudeCommand(com.agclio.data.agent.claude.ClaudeAppCommand.Plugins) }
        } else null,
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
            currentConversation = currentConv,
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
                    viewModel.attachThreadReference(thread).onSuccess {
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
        com.agclio.ui.dsh.DshTrajectoryDialog(
            snapshot = dshTrajectory,
            onDismiss = { dialogs.showDshTrajectoryDialog = false }
        )
    }
    if (dialogs.showDshGoalDialog && mode.isDsh && !isReadOnlyChat) {
        val dshGoal by viewModel.dshGoalState.collectAsStateWithLifecycle()
        androidx.compose.runtime.LaunchedEffect(currentConv?.id) { viewModel.refreshDshGoal() }
        com.agclio.ui.dsh.DshGoalDialog(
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
    isReadOnlyChat -> null
    mode.isClaude -> { { commands.handleClaudeCommand(com.agclio.data.agent.claude.ClaudeAppCommand.Mcp) } }
    mode.isCodex -> if (currentConv?.isCloud == true) null else { { commands.handleCodexCommand(com.agclio.data.agent.codex.CodexSessionFacade.AppCommand.MCP) } }
    mode.isOpenCode || mode.isDsh -> { {
        dialogs.settingsRequest = ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.SHARED_MCP)
    } }
    mode.isAgy || (isAgyAcpChat && !AuthPreferences.currentRemoteMode) -> { {
        commands.openAgyConfig(isAgyAcpChat, com.agclio.ui.settings.SettingsSection.MCP)
    } }
    else -> null
}
