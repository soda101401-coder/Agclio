package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.settings.SettingsDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DrawerState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ChatSettingsOverlay(
    request: ChatSettingsRequest?,
    isVisible: Boolean,
    viewModel: ChatViewModel,
    statuses: ChatAgentStatuses,
    onNavigateToTerminal: () -> Unit,
    onDismiss: () -> Unit,
) {
    val overlayContext = LocalContext.current
    val claudeSettingsDeps = remember(viewModel) {
        ai.antigem.ui.claude.ClaudeSettingsDeps(
            viewModel.claudeAccount, viewModel.claudeConfig, viewModel.claudeBackend, viewModel.claudePrefs
        )
    }
    var skipSettingsExit by remember { mutableStateOf(false) }
    var lastRequest by remember { mutableStateOf<ChatSettingsRequest?>(null) }
    val visible = request != null
    val reducedMotion = AgclioDesign.reducedMotion
    SideEffect { if (request != null) lastRequest = request }
    LaunchedEffect(visible) {
        if (visible) {
            skipSettingsExit = false
            return@LaunchedEffect
        }
        // Both system back and the header lead here. Re-read the requested agent only.
        val closed = lastRequest?.takeIf { it.returnToChat } ?: return@LaunchedEffect
        when {
            closed.codexPage != null -> viewModel.codexBackend.refreshStatus()
            closed.openCodePage != null -> viewModel.openCodeBackend.refreshStatus()
            closed.claudePage != null -> viewModel.claudeAccount.refreshStatus()
            closed.dshPage != null -> viewModel.dshBackend.refreshAccountInfo()
            closed.section == ai.antigem.ui.settings.SettingsSection.AGY_CLI &&
                !(closed.agyUseAcp ?: statuses.selectedAgyAcpMode) -> ai.antigem.data.remote.BridgeInfo.refreshAgyCli()
        }
    }
    AnimatedVisibility(
        visible = visible,
        enter = AppMotion.Transitions.sidePanelEnter(reducedMotion),
        exit = if (skipSettingsExit) ExitTransition.None
            else AppMotion.Transitions.sidePanelExit(reducedMotion),
        modifier = Modifier.fillMaxSize()
    ) {
        val active = request ?: lastRequest ?: ChatSettingsRequest()
        SettingsDialog(
            isActive = isVisible && visible,
            authPreferences = viewModel.authPreferences,
            agyIsServerOnline = viewModel.agyBackend.isServerOnline,
            agyIsBridgeOnline = viewModel.agyBackend.isBridgeOnline,
            agyAuthInfo = viewModel.agyBackend.agyAuthInfo,
            onClearAgyCsrfToken = { viewModel.agyHubClient.clearCsrfToken() },
            onCancelAgyLogin = { viewModel.agyBackend.cancelAgyLogin() },
            onLogoutAgyHub = { viewModel.agyBackend.logoutFromAgyHub() },
            mcpManager = viewModel.mcpManager,
            pluginsManager = viewModel.pluginsManager,
            securityManager = viewModel.securityManager,
            claude = claudeSettingsDeps,
            openCode = viewModel.openCodeBackend,
            codex = viewModel.codexBackend,
            dsh = viewModel.dshBackend,
            paseo = viewModel.paseoBackend,
            agyStatus = statuses.agyHubEntry?.takeIf { it.agent in statuses.enabledAgents },
            enabledAgents = statuses.enabledAgents,
            isApplyingAgents = statuses.isApplyingAgents,
            onApplyAgents = { viewModel.applyAgents(it) },
            initialSection = active.section,
            returnToCaller = active.returnToChat,
            agySettingsUseAcp = active.agyUseAcp.takeIf {
                active.section == ai.antigem.ui.settings.SettingsSection.AGY_CLI ||
                    active.section == ai.antigem.ui.settings.SettingsSection.COMMANDS ||
                    active.section == ai.antigem.ui.settings.SettingsSection.MCP
            },
            agyConfigRuntimeId = active.agyConfigRuntimeId,
            agyConfigWorkspace = active.agyConfigWorkspace,
            initialClaudePage = active.claudePage,
            initialOpenCodePage = active.openCodePage,
            initialCodexPage = active.codexPage,
            initialDshPage = active.dshPage,
            codexMcpThreadId = active.codexMcpThreadId,
            claudeMcpConversation = active.claudeMcpConversation,
            openCodeMcpConversation = active.openCodeMcpConversation,
            onOpenLocalTerminal = onNavigateToTerminal,
            onOpenProject = { project ->
                viewModel.selectChatWorkspace(project)
            },
            onDismiss = onDismiss,
            teamModelCatalog = { kind, acpProviderId ->
                val acpSessions = viewModel.acpBackend.sessions.value.values
                fun acpModelsFor(providerId: String): List<AiModel> = acpSessions
                    .filter { it.transcript.provider.id == providerId }
                    .flatMap { state ->
                        viewModel.acpBackend.controls(state.transcript.conversation.id)?.models.orEmpty()
                    }
                    .distinctBy { it.id }
                    .map { AiModel(id = it.id, displayName = it.displayName) }

                if (!acpProviderId.isNullOrBlank()) {
                    acpModelsFor(acpProviderId)
                } else {
                    val acpPreferred = if (AcpPreferences.get(overlayContext).selection(kind) == "acp") {
                        AcpPreferences.builtIn(kind)?.id?.let(::acpModelsFor).orEmpty()
                    } else {
                        emptyList()
                    }
                    acpPreferred.ifEmpty {
                        when (kind) {
                            AgentKind.CODEX -> viewModel.codexBackend.availableModels.value
                            AgentKind.CLAUDE -> viewModel.claudeBackend.availableModels.value
                            AgentKind.OPENCODE -> viewModel.openCodeBackend.availableModels.value
                            AgentKind.AGY -> viewModel.agyBackend.enabledModels.value
                                .ifEmpty { viewModel.agyBackend.availableModels.value }
                                .ifEmpty { acpModelsFor("agy") }
                            AgentKind.DSH -> viewModel.dshBackend.availableModels.value
                        }
                    }
                }
            },
            onPredictiveDismiss = {
                skipSettingsExit = true
                onDismiss()
            }
        )
    }
}

@Composable
internal fun ChatAccountsDialogHost(
    visible: Boolean,
    viewModel: ChatViewModel,
    statuses: ChatAgentStatuses,
    drawerState: DrawerState,
    onOpenSettings: (ChatSettingsRequest) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val scope = rememberCoroutineScope()
    val acpAccount = statuses.observedAgyAcpAccount?.takeIf { it.runtimeId == statuses.runtimeSelection.id }
    val overviewAgy = if (statuses.selectedAgyAcpMode) agyAcpStatusEntry(acpAccount, overview = true) else statuses.agyHubEntry
    val overviewProviders by viewModel.openCodeBackend.connectedProviders.collectAsStateWithLifecycle()
    val overviewOpenCode = ai.antigem.ui.agents.openCodeStatusEntry(
        state = statuses.openCodeState,
        status = statuses.openCodeStatus,
        serverRestarting = if (statuses.nativeOpenCode) statuses.rustRestarting else statuses.serverRestarting,
        onSetup = {}, onRestartServer = {}, onRetry = {}
    )
    val runtimeGate = statuses.localRuntimeEntry
    fun gated(entry: ai.antigem.ui.agents.AgentStatusEntry?): ai.antigem.ui.agents.AgentStatusEntry? =
        entry?.takeIf { it.agent in statuses.enabledAgents }?.let {
            if (it.agent == ai.antigem.domain.model.AgentKind.DSH && statuses.dshRemote) it
            else runtimeGate?.copy(agent = it.agent) ?: it
        }
    val openRuntimeSetup: () -> Unit = {
        scope.launch { drawerState.close() }
        runtimeGate?.action?.onClick?.invoke()
    }
    ai.antigem.ui.agents.AccountsDialog(
        agy = gated(overviewAgy),
        agyIdentity = if (runtimeGate != null) null else if (statuses.selectedAgyAcpMode) acpAccount?.email else if (statuses.agyAuthInfo.isLoggedIn)
            listOf(statuses.agyAuthInfo.email, statuses.agyAuthInfo.userTier.ifBlank { statuses.agyAuthInfo.planName })
                .filter { it.isNotBlank() }.joinToString(" · ") else null,
        onAgySettings = if (runtimeGate != null) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGY_CLI, returnToChat = true))
            }
        },
        claude = gated(statuses.claudeEntry),
        claudeIdentity = if (runtimeGate != null) null else statuses.claudeStatus?.auth?.takeIf { it.loggedIn }?.email,
        onClaudeSettings = if (runtimeGate != null) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.CLAUDE_PAGE,
                    returnToChat = true,
                    claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT
                ))
            }
        },
        codex = gated(statuses.codexEntry),
        codexIdentity = if (runtimeGate != null) null else statuses.codexAccount?.let { account ->
            listOfNotNull(account.email, account.plan?.replaceFirstChar { it.uppercase() })
                .filter { it.isNotBlank() }.joinToString(" · ")
        },
        onCodexSettings = if (runtimeGate != null) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE,
                    codexPage = if (statuses.codexEntry?.needsInstall == true) ai.antigem.ui.codex.CodexSettingsPage.SERVER
                        else ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT,
                    returnToChat = true,
                ))
            }
        },
        openCode = gated(overviewOpenCode),
        openCodeIdentity = if (runtimeGate != null) null else overviewProviders.takeIf { it.isNotEmpty() }?.let {
            if (it.size <= 2) it.joinToString(", ") else stringResource(R.string.main_ui_providers, it.size)
        },
        onOpenCodeSettings = if (runtimeGate != null) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.OPENCODE_PAGE,
                    returnToChat = true,
                    openCodePage = if (overviewOpenCode.isReady) ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                        else ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER
                ))
            }
        },
        dsh = gated(statuses.dshEntry),
        dshIdentity = if (runtimeGate != null && !statuses.dshRemote) null else statuses.dshAccountState.profile?.let { profile ->
            listOfNotNull(profile.name, profile.contact).distinct().joinToString(" · ").ifBlank { null }
        },
        onDshSettings = if (runtimeGate != null && !statuses.dshRemote) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.DSH_PAGE,
                    dshPage = if (statuses.dshEntry?.needsInstall == true || (statuses.dshRemote && !statuses.dshConnected))
                        ai.antigem.ui.dsh.DshSettingsPage.SERVER else ai.antigem.ui.dsh.DshSettingsPage.ACCOUNT,
                    returnToChat = true,
                ))
            }
        },
        onDismiss = onDismiss
    )
}

@Composable
internal fun ChatCheckpointAndActionDialogsHost(
    viewModel: ChatViewModel,
    currentConv: ai.antigem.domain.model.Conversation?,
    mode: ChatAgentMode,
    isReadOnlyChat: Boolean,
    isActivelyRunning: Boolean,
    newChatEmpty: Boolean,
    messageCheckpoints: Map<String, ai.antigem.data.checkpoint.CheckpointSummary>,
    restoreSheetFor: Pair<ChatMessage, ai.antigem.data.checkpoint.CheckpointSummary>?,
    onSetRestoreSheetFor: (Pair<ChatMessage, ai.antigem.data.checkpoint.CheckpointSummary>?) -> Unit,
    pendingMessageAction: PendingMessageAction?,
    onClearPendingMessageAction: () -> Unit,
    inputState: TextFieldState,
    onUserSentMessage: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val checkpointSettings by ai.antigem.data.checkpoint.ProjectCheckpoints.settings.collectAsStateWithLifecycle()
    var trackProjectAsk by remember(currentConv?.id, currentConv?.workspaceUri) {
        mutableStateOf<Pair<ai.antigem.data.checkpoint.CheckpointProjectState, String>?>(null)
    }
    val askedTrackProjects = remember { mutableSetOf<Pair<String, String>>() }
    val newChatProjectPath = ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
    LaunchedEffect(newChatProjectPath, newChatEmpty, checkpointSettings?.mode, currentConv?.isCloud) {
        val path = newChatProjectPath ?: return@LaunchedEffect
        if (!newChatEmpty || currentConv?.isCloud == true) return@LaunchedEffect
        if (checkpointSettings?.mode != ai.antigem.data.checkpoint.CheckpointSettings.MODE_SELECTED) return@LaunchedEffect
        val storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope()
        val requestKey = storage to path
        if (requestKey in askedTrackProjects) return@LaunchedEffect
        delay(400)
        val st = ai.antigem.data.checkpoint.ProjectCheckpoints.projectState(path, storage).getOrElse {
            AppToastHelper.showToast(it.message ?: "无法读取项目检查点设置", ChatToastType.ERROR)
            return@LaunchedEffect
        }
        if (st.shouldAsk) {
            askedTrackProjects.add(requestKey)
            trackProjectAsk = st to storage
        }
    }
    restoreSheetFor?.let { (msg, cp) ->
        val conversationId = currentConv?.id
        val path = ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
        if (path == null || conversationId == null) {
            onSetRestoreSheetFor(null)
        } else {
            ai.antigem.ui.checkpoint.CheckpointRestoreSheet(
                projectPath = path,
                checkpoint = cp,
                onDismiss = { onSetRestoreSheetFor(null) },
                onRestoreChat = if (isReadOnlyChat || mode.isAcp || mode.isPaseo) null else {
                    {
                        val active = viewModel.currentConversation.value
                        if (active == null || active.id != conversationId ||
                            ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(active.workspaceUri) != path) {
                            AppToastHelper.showToast("对话所属项目已切换，未回退对话。", ChatToastType.ERROR)
                        } else {
                            viewModel.revertAndEditLastUserMessage(msg) { restoredText ->
                                inputState.setTextAndPlaceCursorAtEnd(restoredText)
                            }
                        }
                    }
                },
                agentBusy = isActivelyRunning,
                otherRunningChats = viewModel.runningChatsInProject(path)
            )
        }
    }
    trackProjectAsk?.let { (st, storage) ->
        ai.antigem.ui.checkpoint.TrackProjectDialog(st) { answer ->
            trackProjectAsk = null
            if (answer != null) scope.launch {
                ai.antigem.data.checkpoint.ProjectCheckpoints.setDecision(st.path, answer, storage).onFailure {
                    askedTrackProjects.remove(storage to st.path)
                    AppToastHelper.showToast(it.message ?: "无法保存项目检查点设置", ChatToastType.ERROR)
                }
            }
        }
    }
    pendingMessageAction?.let { action ->
        val isNativeForkAgent = mode.isClaude || mode.isOpenCode || mode.isCodex || mode.isDsh
        val cp = messageCheckpoints[action.message.id]
        val messageText = when {
            isNativeForkAgent && action.type == MessageActionType.EDIT ->
                stringResource(R.string.chat_screen_this_chat_goes_back_to_right_before)
            isNativeForkAgent ->
                stringResource(R.string.chat_screen_this_chat_goes_back_to_right_before_2,
                    if (mode.isOpenCode) "OpenCode" else if (mode.isCodex) "Codex" else if (mode.isDsh) "DeepSeek DSH" else "Claude")
            action.type == MessageActionType.EDIT ->
                stringResource(R.string.chat_screen_editing_this_message_will_delete_the_subsequent)
            else ->
                stringResource(R.string.chat_screen_retrying_will_delete_the_current_response_and)
        }
        val confirmText = when {
            isNativeForkAgent && action.type == MessageActionType.EDIT -> stringResource(R.string.chat_screen_edit)
            action.type == MessageActionType.EDIT -> stringResource(R.string.chat_screen_edit_delete)
            else -> stringResource(R.string.chat_screen_regenerate)
        }
        DsConfirmDialog(
            title = if (action.type == MessageActionType.EDIT) stringResource(R.string.chat_screen_edit_message)
                else stringResource(R.string.chat_screen_regenerate_response),
            confirmLabel = confirmText,
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val target = action.message
                if (action.type == MessageActionType.EDIT) {
                    viewModel.revertAndEditLastUserMessage(target) { restoredText ->
                        inputState.setTextAndPlaceCursorAtEnd(restoredText)
                    }
                } else {
                    viewModel.retryMessage(target)
                    onUserSentMessage()
                }
                onClearPendingMessageAction()
            },
            onDismiss = onClearPendingMessageAction,
            message = messageText,
            destructive = action.type == MessageActionType.EDIT && !isNativeForkAgent,
            content = if (action.type == MessageActionType.EDIT && cp != null) {
                {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .clickable(role = Role.Button) {
                                onSetRestoreSheetFor(action.message to cp)
                                onClearPendingMessageAction()
                            }
                            .padding(
                                horizontal = AgclioDesign.spacing.sm,
                                vertical = AgclioDesign.spacing.sm
                            )
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.History,
                            contentDescription = null,
                            tint = AppColors.info,
                            modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                        )
                        Spacer(Modifier.width(AgclioDesign.spacing.sm))
                        Text(
                            text = stringResource(R.string.chat_screen_put_files_back_too_use_this_message),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = AppColors.info
                        )
                    }
                }
            } else null
        )
    }
}

@Composable
internal fun ChatNativeOverlaysHost(
    viewModel: ChatViewModel,
    currentConv: ai.antigem.domain.model.Conversation?,
    mode: ChatAgentMode,
    statuses: ChatAgentStatuses,
    newChatAgent: AgentKind,
    conversationDirectory: String,
    isActivelyRunning: Boolean,
    showCodexBackgroundTerminals: Boolean,
    onDismissCodexBackgroundTerminals: () -> Unit,
    showCodexGoal: Boolean,
    onDismissCodexGoal: () -> Unit,
    nativeChildrenConversation: String?,
    nativeLiveChildId: String?,
    onDismissNativeChildren: () -> Unit,
) {
    ai.antigem.ui.agents.BridgeVersionDialog()
    currentConv?.id?.takeIf { it.isNotBlank() && mode.isCodex }?.let { conversationId ->
        if (showCodexBackgroundTerminals) {
            CodexBackgroundTerminalsSheet(viewModel.codexBackend, conversationId, onDismissCodexBackgroundTerminals)
        }
        if (showCodexGoal) {
            CodexGoalSheet(viewModel.rustSessionHub.v2Services, conversationId, onDismissCodexGoal)
        }
    }
    nativeChildrenConversation?.takeIf { it == currentConv?.id }?.let { conversationId ->
        if (mode.isAcp) {
            AgyNativeChildHistorySheet(
                viewModel.acpBackend, conversationId,
                initialLiveChildId = nativeLiveChildId,
                onDismiss = onDismissNativeChildren
            )
        } else if (mode.isCodex) {
            CodexNativeChildrenSheet(
                viewModel.codexBackend, conversationId,
                initialChildId = nativeLiveChildId,
                onDismiss = onDismissNativeChildren
            )
        }
    }
}
