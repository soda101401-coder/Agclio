@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import ai.antigem.ui.designsystem.DsAnchoredPopupMotion
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.compose.ui.unit.IntRect

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.*
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.FileLinkHandler
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import ai.antigem.data.agent.claude.limitsOf
import androidx.compose.ui.focus.FocusRequester
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelQuota
import ai.antigem.data.agent.paseo.PaseoChatUsage
import ai.antigem.data.agent.paseo.PaseoPermission
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoSelectionState


@Stable
internal data class ChatComposerUiState(
    val currentConv: Conversation?,
    val messages: List<ChatMessage>,
    val attachments: List<ai.antigem.domain.model.ChatAttachment>,
    val chatSubagents: List<Conversation>,
    val cloudProjects: List<ai.antigem.data.agent.agy.AgyCloud.CloudProject>,
    val claudePending: List<ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission>,
    val openCodePending: List<ai.antigem.data.agent.opencode.OpenCodeTranscript.Permission>,
    val codexPending: List<ai.antigem.data.agent.codex.CodexPending>,
    val claudeStartup: String?,
    val claudeChatState: ai.antigem.data.agent.claude.ClaudeStatus,
    val claudeState: ai.antigem.data.agent.claude.ClaudeStatus,
    val openCodeState: ai.antigem.data.agent.opencode.OpenCodeState,
    val codexState: ai.antigem.data.agent.codex.CodexState,
    val paseoConnected: Boolean,
    val paseoPermission: PaseoPermission?,
    val paseoProviders: List<PaseoProvider>,
    val paseoSelection: PaseoSelectionState,
    val paseoChatUsage: PaseoChatUsage?,
    val paseoTurnBehavior: String,
    val shouldFoldTools: Boolean,
    val activeConversationKey: String,
    val selectedModelId: String,
    val currentModel: AiModel,
    val currentQuota: ModelQuota?,
    val systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    val isAgyChat: Boolean,
    val isClaudeChat: Boolean,
    val isOpenCodeChat: Boolean,
    val isCodexChat: Boolean,
    val isPaseoChat: Boolean,
    val isReadOnlyChat: Boolean,
    val isActivelyRunning: Boolean,
    val isBackgroundActive: Boolean,
    val serverRestarting: Boolean,
    val agyNotInstalled: Boolean,
    val activeRunState: ai.antigem.domain.model.AgentRunSnapshot = ai.antigem.domain.model.AgentRunSnapshot.IDLE,
    val activeContextState: ai.antigem.domain.model.ContextWindowState = ai.antigem.domain.model.ContextWindowState.EMPTY,
    val activeSessionUsage: ai.antigem.domain.model.SessionUsageSummary = ai.antigem.domain.model.SessionUsageSummary.EMPTY,
    val isAttachmentMenuOpen: Boolean = false,
    val isModelPopoverOpen: Boolean = false,
    val showModelQuota: Boolean = true,
    val showContextUsage: Boolean = true,
    val contextAtComposerTop: Boolean = false,
    val draftAgent: AgentKind,
    val routedControls: ai.antigem.data.agent.AgentChatControls?
)

@Stable
internal class ChatComposerCallbacks(
    val openClaudeSetup: () -> Unit,
    val handleClaudeCommand: (ai.antigem.data.agent.claude.ClaudeAppCommand) -> Unit,
    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexChatBackend.AppCommand) -> Unit,
    val showToast: (String, ChatToastType?) -> Unit,
    val onOpenClaudeLogin: () -> Unit,
    val onOpenCloudProjects: () -> Unit,
    val onOpenCloudPreview: () -> Unit,
    val onOpenCloudRunCommand: () -> Unit,
    val onOpenModelSelector: () -> Unit,
    val onPickSiwc: () -> Unit,
    val onSetModelPopoverOpen: (Boolean) -> Unit = {},
    val onOpenAttachmentSelector: () -> Unit,
    val onOpenStopConfirm: () -> Unit,
    val onOpenPaseoUsage: () -> Unit,
    val onSetPaseoDelegateParent: (String?) -> Unit,
    val onSetPaseoFoldOverride: (Boolean?) -> Unit,
    val onSetPaseoTurnBehavior: (String) -> Unit,
    val onSetExpandedToolRuns: (Set<String>) -> Unit,
    val onUserSentMessage: () -> Unit,
    val onOpenChatTelemetry: () -> Unit = {},
    val onOpenAgyPermissions: (Boolean) -> Unit = {},
    val onOpenCodexPermissions: () -> Unit = {},
    val onOpenTerminal: () -> Unit = {}
)

/**
 * Chat composer area: agent approval & question panels, agent-specific control strips,
 * turn status pill, and [ChatInputBar].
 * Subscribes directly to composer-only flows
 * ([ChatViewModel.isUploadingAttachment], [ChatViewModel.attachmentProgress]).
 */
@Composable
internal fun ChatComposerArea(
    viewModel: ChatViewModel,
    inputState: androidx.compose.foundation.text.input.TextFieldState,
    chatInputFocusRequester: FocusRequester,
    fileLinkHandler: FileLinkHandler,
    state: ChatComposerUiState,
    callbacks: ChatComposerCallbacks,
    composerWidthPx: Int,
    onComposerWidthChanged: (Int) -> Unit,
    onAttachmentAnchorChanged: (IntRect) -> Unit,
    onTurnStatusChanged: (AgentRunSnapshot?, Boolean) -> Unit,
    onDockedQuestionChanged: (String?) -> Unit,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var workspaceExpanded by remember { mutableStateOf(false) }
    var workspaceRuntimeTab by remember { mutableStateOf(false) }
    var workspaceAnchor by remember { mutableStateOf<IntRect?>(null) }
    var modelAnchor by remember { mutableStateOf<IntRect?>(null) }
    val workspaceTransition = remember { androidx.compose.animation.core.MutableTransitionState(false) }
    workspaceTransition.targetState = workspaceExpanded
    LaunchedEffect(state.activeConversationKey, state.isModelPopoverOpen, state.isAttachmentMenuOpen, state.isReadOnlyChat, state.isActivelyRunning) {
        workspaceExpanded = false
    }
    BackHandler(enabled = workspaceExpanded) { workspaceExpanded = false }
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend

    val isUploadingAttachment by viewModel.isUploadingAttachment.collectAsState()
    val attachmentIds = remember(state.attachments) { state.attachments.mapTo(HashSet()) { it.id } }
    val focusedProgress = remember(viewModel, attachmentIds) {
        viewModel.attachmentProgress.map { progress -> progress.filterKeys { it in attachmentIds } }.distinctUntilChanged()
    }
    val attachmentProgress = key(state.currentConv?.id, attachmentIds) {
        focusedProgress.collectAsStateWithLifecycle(initialValue = emptyMap()).value
    }

    val currentConv = state.currentConv
    val activeControls = state.routedControls?.takeIf { it.conversationId == currentConv?.id }
    val acpComposerFlow = remember(viewModel, currentConv?.id) {
        val id = currentConv?.id
        viewModel.activeAcp.map { session ->
            session?.takeIf { it.transcript.conversation.id == id }?.let {
                Triple(it.elicitations.firstOrNull(), it.transcript.conversation.sessionId, it.transcript.runtimeId to it.error)
            }
        }.distinctUntilChanged()
    }
    val acpComposer = key(currentConv?.id) {
        acpComposerFlow.collectAsStateWithLifecycle(initialValue = null).value
    }
    val acpQuestion = acpComposer?.first
    val isSiwc = currentConv?.siwcAccountId != null
    val hasBackendControls = isSiwc || activeControls != null || currentConv?.acpProvider != null
    val draftAgent = state.draftAgent
    val chatControlQuota by viewModel.activeChatQuota.collectAsState()
    val messages = state.messages
    val attachments = state.attachments
    val queuedMessages by viewModel.queuedMessages.collectAsStateWithLifecycle()
    val chatSubagents = state.chatSubagents
    val cloudProjects = state.cloudProjects
    val pendingApprovals = if (state.isAgyChat) viewModel.pendingApprovals.collectAsStateWithLifecycle().value else emptyList()
    val claudePending = state.claudePending
    val openCodePending = state.openCodePending
    val codexPending = state.codexPending
    val claudeStartup = state.claudeStartup
    val claudeChatState = state.claudeChatState
    val claudeState = state.claudeState
    val openCodeState = state.openCodeState
    val codexState = state.codexState
    val paseoConnected = state.paseoConnected
    val paseoPermission = state.paseoPermission
    val paseoProviders = state.paseoProviders
    val paseoSelection = state.paseoSelection
    val paseoChatUsage = state.paseoChatUsage
    val paseoTurnBehavior = state.paseoTurnBehavior
    val shouldFoldTools = state.shouldFoldTools
    val activeConversationKey = state.activeConversationKey
    val latestConversationKey by rememberUpdatedState(activeConversationKey)
    val selectedModelId = state.selectedModelId
    val currentModel = state.currentModel
    val currentQuota = state.currentQuota
    val systemConnectionState = state.systemConnectionState
    val isAgyChat = state.isAgyChat
    val isClaudeChat = state.isClaudeChat
    val isOpenCodeChat = state.isOpenCodeChat
    val isCodexChat = state.isCodexChat
    val isPaseoChat = state.isPaseoChat
    val isReadOnlyChat = state.isReadOnlyChat
    val isActivelyRunning = state.isActivelyRunning
    val isBackgroundActive = state.isBackgroundActive
    val serverRestarting = state.serverRestarting
    val agyNotInstalled = state.agyNotInstalled
    val modelControlsReady = !serverRestarting && when {
        hasBackendControls -> activeControls?.connection == ai.antigem.data.agent.AgentConnection.READY &&
            activeControls.models.isNotEmpty()
        isPaseoChat -> paseoConnected
        isClaudeChat -> claudeChatState == ai.antigem.data.agent.claude.ClaudeStatus.READY
        isCodexChat -> codexState != ai.antigem.data.agent.codex.CodexState.OFFLINE &&
            codexState != ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED &&
            codexState != ai.antigem.data.agent.codex.CodexState.DISABLED &&
            codexState != ai.antigem.data.agent.codex.CodexState.OUTDATED &&
            codexState != ai.antigem.data.agent.codex.CodexState.SIGNED_OUT
        isOpenCodeChat -> !openCodeState.isBlocking
        else -> !agyNotInstalled && systemConnectionState.canSend
    }
    // SIWC has no native CLI. Returning to a native mode uses the remembered Agent.
    val primaryAgent = when {
        isSiwc -> draftAgent
        isPaseoChat -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider)
        else -> currentConv?.agent ?: draftAgent
    }
    val teamSupported = primaryAgent?.let { ai.antigem.data.agent.paseo.teamProviderId(it) } != null
    val isAgyAcp = currentConv?.acpProvider == "agy" ||
        (currentConv == null && primaryAgent == AgentKind.AGY &&
            !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
            ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp")
    // Cloud inference is selectable independently of local CLI connectivity.
    LaunchedEffect(isReadOnlyChat) {
        if (isReadOnlyChat) callbacks.onSetModelPopoverOpen(false)
    }

    val openClaudeSetup = callbacks.openClaudeSetup
    val handleClaudeCommand = callbacks.handleClaudeCommand
    val handleCodexCommand = callbacks.handleCodexCommand
    fun showToast(message: String, type: ChatToastType? = null) = callbacks.showToast(message, type)
                // Agent prompts docked above the input (both agents): permission requests, then questions
                val approvalMessages = if (isCodexChat && codexPending.isNotEmpty()) messages else emptyList()
                val approvalItems = remember(activeConversationKey, activeControls?.approval, currentConv?.agent, paseoPermission, isPaseoChat, pendingApprovals, claudePending, openCodePending, codexPending, approvalMessages, isClaudeChat, isOpenCodeChat, isCodexChat, context) {
                    if (isPaseoChat) {
                        listOfNotNull(paseoPermission?.let { pending ->
                            pending.toApprovalItem(currentConv?.agent ?: AgentKind.AGY) { action ->
                                viewModel.paseoBackend.answerPermission(pending, action)
                            }
                        })
                    } else if (activeControls != null && currentConv != null) {
                        listOfNotNull(activeControls?.approval?.toApprovalItem(currentConv.agent, viewModel::answerChatApproval))
                    } else if (isCodexChat) {
                        ai.antigem.ui.codex.codexApprovalItems(context, codexPending, codexBackend, approvalMessages)
                    } else if (isOpenCodeChat) {
                        ai.antigem.ui.opencode.openCodeApprovalItems(openCodePending, openCodeBackend)
                    } else if (isClaudeChat) {
                        ai.antigem.ui.claude.claudeApprovalItems(context, claudePending, claudeBackend)
                    } else {
                        ai.antigem.ui.agents.agyApprovalItems(
                            context,
                            pendingApprovals,
                            onApprove = { toolCall, msgId, scope -> viewModel.approveAndExecuteTerminalTool(toolCall, msgId, scope) },
                            onReject = { toolCall, msgId, reason -> viewModel.rejectTerminalTool(toolCall, msgId, reason) }
                        )
                    }
                }
                // keep the last requests on screen while the panel animates away
                val lastApprovalItems = remember(activeConversationKey) { arrayOf(emptyList<ai.antigem.ui.agents.ApprovalItem>()) }
                SideEffect { if (approvalItems.isNotEmpty()) lastApprovalItems[0] = approvalItems }
                DsExpandableContent(
                    expanded = approvalItems.isNotEmpty()
                ) {
                    val outgoing = approvalItems.isEmpty()
                    ai.antigem.ui.agents.AgentApprovalPanel(
                        items = approvalItems.ifEmpty { lastApprovalItems[0] },
                        onAllowAll = if (outgoing || activeControls != null || isPaseoChat) null else if (isCodexChat) {
                            { codexPending.forEach { codexBackend.approve(it.key) } }
                        } else if (isOpenCodeChat) {
                            { openCodePending.forEach { openCodeBackend.replyPermission(it.id, "once") } }
                        } else if (isClaudeChat) {
                            { claudePending.filter { it.toolName != "ExitPlanMode" }.forEach { claudeBackend.approveToolAlways(it.toolUseId, -1) } }
                        } else {
                            { viewModel.approveAllPendingTools(pendingApprovals) }
                        },
                        onDenyAll = if (outgoing || activeControls != null || isPaseoChat) null else if (isCodexChat) {
                            { codexPending.forEach { codexBackend.deny(it.key) } }
                        } else if (isOpenCodeChat) {
                            { openCodePending.forEach { openCodeBackend.replyPermission(it.id, "reject") } }
                        } else if (isClaudeChat) {
                            { claudePending.forEach { claudeBackend.rejectToolById(it.toolUseId, null) } }
                        } else {
                            { viewModel.rejectAllPendingTools(pendingApprovals) }
                        }
                    )
                }

                val pendingQuestion = remember(activeConversationKey, messages, currentConv?.agent) {
                    ai.antigem.ui.agents.findPendingQuestion(
                        currentConv?.agent ?: ai.antigem.domain.model.AgentKind.AGY,
                        messages
                    )
                }
                val dockedQuestion = pendingQuestion?.takeIf {
                    !isReadOnlyChat && acpQuestion == null && approvalItems.isEmpty()
                }
                SideEffect { onDockedQuestionChanged(dockedQuestion?.toolCall?.id) }
                DsExpandableContent(
                    expanded = dockedQuestion != null
                ) {
                    dockedQuestion?.let { q ->
                        ai.antigem.ui.agents.AgentQuestionPanel(
                            question = q,
                            onSubmit = { responses, summary -> viewModel.submitUserChoices(q.toolCall, q.messageId, responses, summary) },
                            onSkip = { responses -> viewModel.skipUserChoices(q.toolCall, q.messageId, responses) },
                            onCancel = { viewModel.cancelUserChoices(q.toolCall, q.messageId) }
                        )
                    }
                }

                if (approvalItems.isEmpty() && !isReadOnlyChat) {
                    acpQuestion?.let { question ->
                        val id = currentConv?.id
                        val attributedSession = question.nativeSessionId?.takeIf {
                            it != acpComposer?.second
                        }
                        if (id != null) AcpElicitationPanel(question, attributedSessionId = attributedSession) { action, content ->
                            viewModel.acpBackend.answerElicitation(id, question.id, action, content)
                        }
                    }
                }

                if (isOpenCodeChat && !isReadOnlyChat) {
                    val childInteractions by openCodeBackend.childInteractions.collectAsStateWithLifecycle()
                    childInteractions.filter { it.parentId == currentConv?.id }.forEach { request ->
                        ai.antigem.ui.designsystem.DsHintBanner(
                            text = request.title + " · " + listOfNotNull(
                                "等待审批".takeIf { request.needsApproval },
                                "等待回复".takeIf { request.needsInput }
                            ).joinToString(" / "),
                            actionLabel = "打开子 Agent",
                            onAction = { viewModel.selectConversation(request.sessionId) }
                        )
                    }
                    ai.antigem.ui.opencode.OpenCodeInboxPanel(openCodeBackend, currentConv?.id)
                    ai.antigem.ui.opencode.OpenCodeNativeRevertPanel(openCodeBackend, currentConv?.id, isActivelyRunning)
                }

                // Claude startup/status and live subagent navigation; model options live in the shared popover.
                if (isClaudeChat) {
                    DsExpandableContent(
                        expanded = claudeStartup != null
                    ) {
                        ai.antigem.ui.claude.ClaudeStartupNotice(claudeStartup ?: "")
                    }
                    if (messages.isNotEmpty() && !serverRestarting) {
                        ai.antigem.ui.claude.ClaudeStatusBanner(
                            state = claudeChatState,
                            onSignIn = { callbacks.onOpenClaudeLogin() },
                            onSetup = openClaudeSetup,
                            onRestartServer = { ai.antigem.data.local.LocalServerManager.restartServer(context) },
                            onRetry = { viewModel.claudeAccount.refreshStatus() }
                        )
                    }
                    LaunchedEffect(claudeBackend) {
                        claudeBackend.controlMessages.collect { message ->
                            showToast(message, ChatToastType.INFO)
                        }
                    }
                }
                // Both native backends publish parent-linked child conversations.
                if ((isClaudeChat || isOpenCodeChat) && chatSubagents.isNotEmpty()) {
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                        ai.antigem.ui.claude.ClaudeSubagentsControl(
                            chatSubagents, onOpen = { id -> fileLinkHandler.onOpenConversation(id) }
                        )
                    }
                }
                // Only surface ACP connection/install strip above composer when disconnected or connecting;
                // reasoning tiers & execution permissions live in the clean Level-1 ComposerModelCardPopover.
                if (isSiwc && !isReadOnlyChat) {
                    val directError by viewModel.siwcProvider.error.collectAsState()
                    when (activeControls?.connection) {
                        ai.antigem.data.agent.AgentConnection.READY -> Unit
                        ai.antigem.data.agent.AgentConnection.CONNECTING -> ai.antigem.ui.designsystem.DsLoadingRow("ChatGPT…")
                        else -> ai.antigem.ui.designsystem.DsConnectionNotice(
                            title = "ChatGPT", detail = directError ?: "Account or model unavailable",
                            actionLabel = stringResource(R.string.agclio_connection_retry), onAction = viewModel::reconnectChatControls)
                    }
                } else if (hasBackendControls && !isReadOnlyChat) {
                    val acpError = acpComposer?.third?.second
                    activeControls?.takeIf { it.connection != ai.antigem.data.agent.AgentConnection.READY }?.let { controls ->
                        AgentConnectionStrip(
                            agent = currentConv?.agent ?: draftAgent,
                            connection = controls.connection,
                            connectionError = acpError,
                            onConnect = viewModel::reconnectChatControls,
                        )
                    }
                }

                // an Antigravity cloud chat: its project, web preview, run a command, the chat on the web
                if (isAgyChat && currentConv?.isCloud == true) {
                    ai.antigem.ui.cloud.CloudChatStrip(
                        projectName = cloudProjects.firstOrNull { it.id == currentConv?.cloudProjectId }?.name,
                        onProject = { callbacks.onOpenCloudProjects() },
                        onPreview = {
                            if (messages.isEmpty()) ai.antigem.ui.components.AppToastHelper.showToast(
                                context.getString(R.string.main_ui_send_the_cloud_agent_a_message_first), ai.antigem.ui.components.ChatToastType.INFO
                            ) else callbacks.onOpenCloudPreview()
                        },
                        onRunCommand = { callbacks.onOpenCloudRunCommand() }
                    )
                }

                // a subagent's chat can only be read: a note instead of the input
                if (isReadOnlyChat) {
                    ai.antigem.ui.claude.ReadOnlySubagentNote(currentConv?.subagentTypeName)
                }

                // Workspace placement is a display preference; the picker and current conversation stay shared.
                LaunchedEffect(context) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context) }
                val navStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsState()
                val showBottomWorkspace = !isSiwc && navStyle == ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE && !isReadOnlyChat
                val workspaceLayout by ai.antigem.data.preferences.ChatNavStylePrefs.workspaceLayout.collectAsState()
                val showLocalRuntime = showBottomWorkspace && !isPaseoChat && currentConv?.isCloud != true &&
                    !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
                var workspaceRuntimeId by remember(currentConv?.id, showLocalRuntime) { mutableStateOf<String?>(null) }
                LaunchedEffect(showLocalRuntime, currentConv?.id, currentConv?.agent, currentConv?.acpProvider,
                    acpComposer?.third?.first, state.codexState, state.openCodeState, state.claudeState,
                    systemConnectionState, workspaceExpanded) {
                    if (!showLocalRuntime) {
                        workspaceRuntimeId = null
                        workspaceRuntimeTab = false
                    } else {
                        workspaceRuntimeId = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            if (currentConv == null) ai.antigem.data.local.RuntimeEnvironments.current(context).id
                            else viewModel.workspaceRuntimeId(currentConv)
                        }
                    }
                }
                val hasWorkspace = if (currentConv?.isCloud == true) currentConv.cloudProjectId != null
                    else !currentConv?.workspaceUri.isNullOrBlank()
                val separateWorkspace = showBottomWorkspace && hasWorkspace &&
                    workspaceLayout == ai.antigem.data.preferences.ComposerWorkspaceLayout.SEPARATE

                val visibleRunSnapshot = if (!isReadOnlyChat) {
                    val conversationId = currentConv?.id
                    val runSnapshot = state.activeRunState.takeIf { it.conversationId == conversationId }
                    val fallbackPhase = when {
                        approvalItems.isNotEmpty() -> AgentRunPhase.WAITING_APPROVAL
                        pendingQuestion != null || acpQuestion != null -> AgentRunPhase.WAITING_INPUT
                        isActivelyRunning || isBackgroundActive -> {
                            val last = messages.lastOrNull()
                            if (last?.role == MessageRole.ASSISTANT && last.isStreaming &&
                                !last.thoughtText.isNullOrEmpty() && last.content.isBlank()
                            ) AgentRunPhase.THINKING else AgentRunPhase.GENERATING
                        }
                        else -> AgentRunPhase.IDLE
                    }
                    val snapshot = runSnapshot?.takeUnless { it.phase == AgentRunPhase.IDLE }
                        ?: AgentRunSnapshot(
                            conversationId = conversationId.orEmpty(),
                            agent = currentConv?.agent ?: AgentKind.AGY,
                            phase = fallbackPhase,
                        )
                    var sawActive by remember(conversationId) { mutableStateOf(false) }
                    var showTerminal by remember(conversationId) { mutableStateOf(false) }
                    LaunchedEffect(conversationId, snapshot.phase) {
                        showTerminal = snapshot.phase.isTerminal && sawActive
                        sawActive = snapshot.isActive
                        if (showTerminal) {
                            delay(2_000L)
                            showTerminal = false
                        }
                    }
                    snapshot.takeIf {
                        it.isActive || (it.phase.isTerminal && (sawActive || showTerminal))
                    }
                } else null
                SideEffect { onTurnStatusChanged(visibleRunSnapshot, separateWorkspace) }

                val workspaceLabel = stringResource(R.string.project_sidebar_select_project)
                val cloudLabel = stringResource(R.string.main_ui_cloud)
                val bottomWorkspaceName = when {
                    currentConv?.isCloud == true -> ai.antigem.data.agent.agy.AgyCloud.projectName(currentConv.cloudProjectId) ?: cloudLabel
                    isPaseoChat -> currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { File(it).name }
                         ?: workspaceLabel
                    else -> currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { File(it).name } ?: workspaceLabel
                }
                val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                val panelHeight = (configuration.screenHeightDp.dp * 0.55f).coerceAtMost(420.dp)
                val panelWidth = (configuration.screenWidthDp.dp - 24.dp).coerceIn(1.dp, 400.dp)

                // Chat Input Bar with Bottom Model & Thinking Selector Pills (Claude Android Style)
                if (!isReadOnlyChat) ChatInputBar(
                    onComposerWidthChanged = onComposerWidthChanged,
                    onAttachmentAnchorChanged = onAttachmentAnchorChanged,
                    onModelAnchorChanged = { modelAnchor = it },
                    isAttachmentMenuOpen = state.isAttachmentMenuOpen,
                    contextState = if (state.showContextUsage) state.activeContextState else null,
                    contextAtTop = state.contextAtComposerTop,
                    onOpenContextDetails = { callbacks.onOpenChatTelemetry() },
                    isOnline = if (hasBackendControls) activeControls?.canSend == true else if (isPaseoChat) paseoConnected else if (isCodexChat) codexState != ai.antigem.data.agent.codex.CodexState.OFFLINE && codexState != ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED && codexState != ai.antigem.data.agent.codex.CodexState.DISABLED && codexState != ai.antigem.data.agent.codex.CodexState.OUTDATED
                        else if (isOpenCodeChat) !openCodeState.isBlocking else if (isClaudeChat) !claudeState.isBlocking else systemConnectionState.canSend,
                    isAuth = if (hasBackendControls || isPaseoChat) true else if (isCodexChat) codexState != ai.antigem.data.agent.codex.CodexState.SIGNED_OUT else if (isOpenCodeChat) true else if (isClaudeChat) claudeChatState != ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT && claudeChatState != ai.antigem.data.agent.claude.ClaudeStatus.SIGNING_IN else systemConnectionState.isAuth,
                    offlineMessage = if (hasBackendControls) "Agent 尚未连接，请稍后重试。" else if (isCodexChat) when (codexState) {
                        ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED -> stringResource(R.string.chat_screen_codex_is_not_installed_on_the_server)
                        ai.antigem.data.agent.codex.CodexState.DISABLED, ai.antigem.data.agent.codex.CodexState.OUTDATED -> stringResource(R.string.chat_screen_restart_the_server_to_use_codex)
                        else -> stringResource(R.string.chat_screen_the_server_is_offline_start_it_to)
                    } else if (isOpenCodeChat) when (openCodeState) {
                        ai.antigem.data.agent.opencode.OpenCodeState.NOT_INSTALLED -> stringResource(R.string.chat_screen_opencode_is_not_installed_on_the_server)
                        ai.antigem.data.agent.opencode.OpenCodeState.DISABLED, ai.antigem.data.agent.opencode.OpenCodeState.OUTDATED -> stringResource(R.string.chat_screen_restart_the_server_to_use_opencode)
                        else -> stringResource(R.string.chat_screen_the_server_is_offline_start_it_to)
                    } else if (isClaudeChat) when (claudeState) {
                        ai.antigem.data.agent.claude.ClaudeStatus.NOT_INSTALLED -> stringResource(R.string.chat_screen_claude_code_is_not_installed_set_it)
                        ai.antigem.data.agent.claude.ClaudeStatus.BRIDGE_OUTDATED -> stringResource(R.string.chat_screen_restart_the_local_server_to_use_claude)
                        else -> stringResource(R.string.chat_screen_the_local_server_is_offline_start_it)
                    } else if (agyNotInstalled) stringResource(R.string.upgrade_201_chat_antigravity_not_installed)
                    else stringResource(R.string.chat_screen_server_is_offline_start_the_server_to),
                    selectedModel = currentModel,
                    quota = if (state.showModelQuota) currentQuota else null,
                    showModelSelector = true,
                    separateWorkspace = separateWorkspace,
                    workspaceStatus = if (separateWorkspace) {
                        {
                            // Reserve the same status slot while idle so the workspace name
                            // never shifts or expands into it when an Agent starts running.
                            Box(Modifier.width(104.dp), contentAlignment = Alignment.CenterEnd) {
                                if (visibleRunSnapshot != null) {
                                    ai.antigem.ui.components.TurnStatusPill(
                                        snapshot = visibleRunSnapshot,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = callbacks.onOpenChatTelemetry,
                                        floatingBackdrop = true,
                                        compact = true,
                                        sampleBackdrop = false
                                    )
                                }
                            }
                        }
                    } else null,
                    workspaceAction = if (showBottomWorkspace) {
                        {
                            Box {
                                Surface(
                                    modifier = Modifier.dsReportButtonAnchor { workspaceAnchor = it },
                                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                                    color = ai.antigem.ui.designsystem.dsMaterialCardColor(
                                        if (workspaceExpanded) MaterialTheme.colorScheme.surfaceContainerHigh
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    ),
                                    border = BorderStroke(AntiGemDesign.borders.hairline,
                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                                ) {
                                    Row(
                                        modifier = Modifier.heightIn(min = 32.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (showLocalRuntime) {
                                            WorkspaceRuntimeDot(workspaceRuntimeId) {
                                                focusManager.clearFocus(force = true)
                                                keyboardController?.hide()
                                                workspaceExpanded = !workspaceExpanded || !workspaceRuntimeTab
                                                workspaceRuntimeTab = true
                                            }
                                        }
                                        Row(
                                            Modifier.weight(1f, fill = false).heightIn(min = 32.dp)
                                                .clickable {
                                                    focusManager.clearFocus(force = true)
                                                    keyboardController?.hide()
                                                    workspaceExpanded = !workspaceExpanded || workspaceRuntimeTab
                                                    workspaceRuntimeTab = false
                                                }
                                                .padding(start = if (showLocalRuntime) 0.dp else 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(DsRoundedIcons.Folder, bottomWorkspaceName, Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.onSurface)
                                            Text(bottomWorkspaceName, fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false))
                                            Icon(if (workspaceExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                                                contentDescription = null, modifier = Modifier.size(12.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                                val anchor = workspaceAnchor
                                if (anchor != null && (workspaceExpanded || workspaceTransition.currentState || !workspaceTransition.isIdle)) {
                                    DsButtonAnchoredPopup(
                                        anchor = anchor,
                                        onDismissRequest = { workspaceExpanded = false },
                                        horizontalAlignment = Alignment.End
                                    ) {
                                        DsAnchoredPopupMotion(
                                            visibleState = workspaceTransition,
                                            origin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
                                        ) {
                                            ai.antigem.ui.designsystem.DsFloatingPopover(
                                                modifier = Modifier.width(panelWidth).heightIn(max = panelHeight),
                                                contentPadding = PaddingValues(0.dp),
                                                cornerRadius = AntiGemDesign.radii.composer,
                                                backdrop = true
                                            ) {
                                                if (showLocalRuntime) {
                                                    Column {
                                                        ai.antigem.ui.designsystem.DsSlidingSelector(
                                                            options = listOf(
                                                                ai.antigem.ui.designsystem.DsSegmentOption(false, stringResource(R.string.agy_cloud_ui_projects)),
                                                                ai.antigem.ui.designsystem.DsSegmentOption(true, stringResource(R.string.workspace_runtime_tab))
                                                            ),
                                                            selected = workspaceRuntimeTab,
                                                            onSelect = { workspaceRuntimeTab = it },
                                                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                                                            style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.Soft,
                                                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                                            equalWidth = true,
                                                            size = ai.antigem.ui.designsystem.DsSlidingSelectorSize.Compact
                                                        )
                                                        Box(Modifier.weight(1f, fill = false)) {
                                                            if (workspaceRuntimeTab) {
                                                                WorkspaceRuntimePanel(workspaceRuntimeId) {
                                                                    workspaceExpanded = false
                                                                    callbacks.onOpenTerminal()
                                                                }
                                                            } else {
                                                                workspacePicker { workspaceExpanded = false }
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    workspacePicker { workspaceExpanded = false }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else null,
                    showStopWhileSending = isPaseoChat,
                    composerActions = if (isPaseoChat) {
                        {
                            PaseoComposerActions(
                                activeTurnBehavior = paseoTurnBehavior.takeIf { isActivelyRunning },
                                onTurnBehavior = { callbacks.onSetPaseoTurnBehavior(it)},
                                usage = paseoChatUsage,
                                onUsage = { callbacks.onOpenPaseoUsage() },
                                foldCompletedSteps = shouldFoldTools,
                                onToggleCompletedSteps = if (messages.isEmpty()) null else {
                                    {
                                        callbacks.onSetPaseoFoldOverride(!shouldFoldTools)
                                        callbacks.onSetExpandedToolRuns(emptySet())
                                    }
                                },
                                onDelegate = currentConv?.id?.takeIf { paseoConnected && !it.startsWith("paseo-draft:") }
                                    ?.let { id -> { callbacks.onSetPaseoDelegateParent(id) } }
                            )
                        }
                    } else null,
                    textFieldState = inputState,
                    onOpenModelSelector = { callbacks.onSetModelPopoverOpen(true) },
                    isStreaming = isActivelyRunning,
                    isBackgroundActive = isBackgroundActive,
                    onSendMessage = { text ->
                        if (hasBackendControls && isActivelyRunning && (activeControls?.canSteer != true || attachments.isNotEmpty())) return@ChatInputBar
                        workspaceExpanded = false
                        val appCmd = if (isClaudeChat && attachments.isEmpty()) claudeBackend.appCommand(text) else null
                        val codexCmd = if (isCodexChat && attachments.isEmpty()) codexBackend.appCommand(text) else null
                        if (codexCmd != null) {
                            val ok = runCatching { handleCodexCommand(codexCmd) }.isSuccess
                            if (ok) {
                                viewModel.clearDraft(activeConversationKey)
                                inputState.clearText()
                            }
                            return@ChatInputBar
                        }
                        val unreadable = if (isClaudeChat) attachments.filter { a ->
                            a.isAudio || a.mimeType?.startsWith("audio/") == true || a.mimeType?.startsWith("video/") == true
                        } else emptyList()
                        if (unreadable.isNotEmpty()) {
                            // Validation failed: preserve user's draft in inputState
                            ai.antigem.ui.components.AppToastHelper.showToast(
                                context.getString(R.string.main_ui_claude_can_t_read_audio_or_video),
                                ai.antigem.ui.components.ChatToastType.ERROR
                            )
                            return@ChatInputBar
                        }
                        val originKey = activeConversationKey
                        if (appCmd != null) {
                            val ok = runCatching { handleClaudeCommand(appCmd) }.isSuccess
                            if (ok) {
                                viewModel.clearDraft(originKey)
                                if (latestConversationKey == originKey && inputState.text.toString() == text) {
                                    inputState.clearText()
                                }
                            }
                            return@ChatInputBar
                        }
                        viewModel.sendMessage(
                            content = text,
                            paseoTurnBehavior = paseoTurnBehavior.takeIf { isPaseoChat && isActivelyRunning },
                            onUndelivered = { failedId, failedText ->
                                val visible = latestConversationKey == failedId
                                val liveDraft = if (visible) androidx.compose.ui.text.input.TextFieldValue(inputState.text.toString(), inputState.selection) else null
                                val recovered = viewModel.restoreFailedDraft(failedId, failedText, liveDraft)
                                if (visible) inputState.edit {
                                    replace(0, length, recovered.text)
                                    selection = recovered.selection
                                }
                            }
                        ) { result ->
                            if (result == SendMessageResult.SUBMITTED) {
                                callbacks.onUserSentMessage()
                                val liveDraft = if (latestConversationKey == originKey)
                                    androidx.compose.ui.text.input.TextFieldValue(inputState.text.toString(), inputState.selection) else null
                                if (viewModel.finishSubmittedDraft(originKey, text, liveDraft)) inputState.clearText()
                            }
                        }
                    },
                    onStopStreaming = { callbacks.onOpenStopConfirm() },
                    attachments = attachments,
                    isUploadingAttachment = isUploadingAttachment,
                    attachmentProgress = attachmentProgress,
                    onRemoveAttachment = { viewModel.removeAttachment(it) },
                    onAttachClick = { callbacks.onOpenAttachmentSelector() },
                    focusRequester = chatInputFocusRequester,
                    queuedMessages = queuedMessages,
                    onSendQueuedNow = { viewModel.sendQueuedNow(currentConv?.id, it) },
                    onDeleteQueued = { viewModel.deleteQueued(currentConv?.id, it) }
                )

                // Compact floating model, quota, reasoning-tier & execution-permission popover card
                val activeModelAnchor = modelAnchor
                if (state.isModelPopoverOpen && !isReadOnlyChat && composerWidthPx > 0 && activeModelAnchor != null) {
                    val quotaWindows: List<ai.antigem.domain.model.QuotaWindowUi>
                    var quotaSections: List<Pair<String, List<ai.antigem.domain.model.QuotaWindowUi>>> = emptyList()
                    val workModes: List<ComposerTierOption>
                    val tierOptions: List<ComposerTierOption>
                    val permissionOptions: List<ComposerPermissionOption>
                    var permissionTitle: String? = null
                    var permissionSource: String? = null
                    var permissionPreResolved = false
                    var additionalOptions: List<ComposerOptionGroup> = emptyList()
                    val rustHostStatus by ai.antigem.data.local.LocalServerManager.rustHostStatus.collectAsState()
                    val rustHostGeneration = remember(rustHostStatus) {
                        ai.antigem.data.local.LocalServerManager.rustHostConnection().generation
                    }

                    when {
                        !modelControlsReady && activeControls?.connection != ai.antigem.data.agent.AgentConnection.READY -> {
                            quotaWindows = emptyList()
                            workModes = emptyList()
                            tierOptions = emptyList()
                            permissionOptions = emptyList()
                        }
                        hasBackendControls && activeControls == null -> {
                            quotaWindows = emptyList()
                            workModes = emptyList()
                            tierOptions = emptyList()
                            permissionOptions = emptyList()
                        }
                        hasBackendControls && activeControls != null -> {
                            val controls = activeControls
                            permissionPreResolved = true
                            // ACP reports account quota groups, not a native ModelQuota per model.
                            // Retain the server group names rather than guessing which group a model belongs to.
                            quotaWindows = emptyList()
                            quotaSections = chatControlQuota?.groups.orEmpty().mapNotNull { group ->
                                val windows = group.windows.filter { it.remaining.isFinite() }.map { window ->
                                    ai.antigem.domain.model.QuotaWindowUi(
                                        label = window.label,
                                        remaining = window.remaining,
                                        resetIso = window.resetIso,
                                        oneDecimal = true
                                    )
                                }
                                windows.takeIf { it.isNotEmpty() }?.let { group.label to it }
                            }
                            if (state.showModelQuota && currentConv?.acpProvider == "agy") {
                                val report = chatControlQuota
                                var quotaNow by remember { mutableStateOf(System.currentTimeMillis()) }
                                LaunchedEffect(report?.observedAtMs) {
                                    while (true) {
                                        quotaNow = System.currentTimeMillis()
                                        delay(1000)
                                    }
                                }
                                val observed = report?.observedAtMs
                                val recent = observed != null && quotaNow - observed in 0L..300_000L
                                quotaSections = if (recent) report?.nativeBuckets.orEmpty()
                                    .filter { it.disabled != true && !it.isExpired(observed, quotaNow) }
                                    .groupBy { it.group }.mapNotNull { (group, buckets) ->
                                        val windows = buckets.mapNotNull { bucket ->
                                            bucket.remainingFraction?.takeIf { it.isFinite() && it in 0f..1f }?.let {
                                                ai.antigem.domain.model.QuotaWindowUi(bucket.label, it, bucket.resetIso, oneDecimal = true)
                                            }
                                        }
                                        windows.takeIf { it.isNotEmpty() }?.let { group to it }
                                    } else emptyList()
                            }
                            val effortControl = controls.options.firstOrNull { it.category == "thought_level" }
                                ?: controls.options.firstOrNull { opt ->
                                    val id = opt.id.lowercase()
                                    val lbl = opt.label.lowercase()
                                    "effort" in id || "thinking" in id || "reasoning" in id || "推理" in lbl
                                }
                            val workMode = controls.options.firstOrNull { opt ->
                                val category = opt.category.orEmpty().lowercase()
                                val id = opt.id.lowercase()
                                opt != effortControl && !id.contains("permission") && !id.contains("approval") &&
                                    // Mixed ACP execution/permission modes are handled by the Rust shortcut catalog.
                                    (currentConv?.acpProvider == "agy" || opt.choices.none { it.id in setOf("accept-edits", "acceptEdits", "agent-full-access", "auto", "dontAsk") }) &&
                                    (category == "mode" || opt.choices.any { it.id.equals("plan", true) || it.id.endsWith("-plan", true) })
                            }
                            workModes = workMode?.choices?.map { choice ->
                                ComposerTierOption(choice.id, choice.label, choice.id == workMode.selectedId, description = choice.description) {
                                    viewModel.selectChatOption(workMode.id, choice.id)
                                }
                            }.orEmpty()
                            val modeCandidates = controls.options.filterNot { it == workMode || it == effortControl }
                            val modeControl = modeCandidates.firstOrNull { opt ->
                                val category = opt.category.orEmpty().lowercase()
                                val id = opt.id.lowercase()
                                category == "permission" || "permission" in id || "approval" in id
                            } ?: modeCandidates.firstOrNull { opt ->
                                val id = opt.id.lowercase()
                                val lbl = opt.label.lowercase()
                                opt.category == "mode" || "mode" in id || "模式" in lbl || "权限" in lbl
                            }
                            tierOptions = effortControl?.choices?.map { c ->
                                ComposerTierOption(
                                    id = c.id,
                                    label = c.label,
                                    selected = c.id == effortControl.selectedId,
                                    description = c.description,
                                    onSelect = {
                                        if (c.id != effortControl.selectedId) viewModel.selectChatOption(effortControl.id, c.id)
                                    }
                                )
                            }.orEmpty()
                            permissionTitle = if (modeControl?.id == "agy-tool-approval") "全局工具审批" else "权限"
                            permissionOptions = modeControl?.choices?.map { c ->
                                ComposerPermissionOption(
                                    id = c.id,
                                    label = c.label,
                                    selected = c.id == modeControl.selectedId,
                                    description = c.description,
                                    onSelect = {
                                        if (c.id != modeControl.selectedId) viewModel.selectChatOption(modeControl.id, c.id)
                                    }
                                )
                            }.orEmpty()
                            additionalOptions = controls.options
                                .filterNot { it == workMode || it == effortControl || it == modeControl }
                                .filter { it.choices.isNotEmpty() }
                                .map { option ->
                                    ComposerOptionGroup(option.label, option.choices.map { choice ->
                                        ComposerTierOption(choice.id, choice.label, choice.id == option.selectedId, description = choice.description) {
                                            if (choice.id != option.selectedId) viewModel.selectChatOption(option.id, choice.id)
                                        }
                                    })
                                }
                            LaunchedEffect(controls.conversationId) { viewModel.refreshChatControlQuota() }
                        }
                        isClaudeChat -> {
                            val models by claudeBackend.modelInfos.collectAsState()
                            val selected by claudeBackend.selectedModelId.collectAsState()
                            val effort by claudeBackend.effort.collectAsState()
                            val appliedEffort by claudeBackend.appliedEffort.collectAsState()
                            val thinking by claudeBackend.thinkingEnabled.collectAsState()
                            val mode by claudeBackend.permissionMode.collectAsState()
                            val limits by claudeBackend.rateLimits.collectAsState()
                            val usage by viewModel.claudeChatUsage.collectAsState()
                            val providerId = ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(selected)
                            val custom = providerId.isNotEmpty()
                            val info = models.firstOrNull { it.value == selected }.takeUnless { custom }
                            val levels = info?.supportedEffortLevels.orEmpty()
                            val groups = remember(usage, limits) {
                                ai.antigem.data.agent.claude.ClaudeQuotaGroups.groups(usage, limits)
                            }
                            remember(context) { ai.antigem.domain.model.ModelGroupPrefs.init(context) }
                            val overrides by ai.antigem.domain.model.ModelGroupPrefs
                                .overrides(ai.antigem.domain.model.QuotaAgent.CLAUDE).collectAsState()
                            quotaWindows = if (!custom) {
                                ai.antigem.data.agent.claude.ClaudeQuotaGroups.groupOf(
                                    selected, currentModel.displayName, groups, overrides
                                )?.headerWindows.orEmpty()
                            } else emptyList()
                            workModes = emptyList()
                            tierOptions = if (levels.isNotEmpty()) (listOf<String?>(null) + levels).map { level ->
                                val label = ai.antigem.ui.claude.effortLabel(context, level) +
                                    if (level == null && appliedEffort != null) " (${ai.antigem.ui.claude.effortLabel(context, appliedEffort)})" else ""
                                ComposerTierOption(level ?: "default", label, level == effort) {
                                    claudeBackend.setEffort(level)
                                }
                            } else emptyList()
                            var claudeCatalog by remember(currentConv?.id, custom, info?.supportsAutoMode, mode) {
                                mutableStateOf<ai.antigem.data.local.RustPermissionManager.CatalogResult?>(null)
                            }
                            LaunchedEffect(currentConv?.id, rustHostGeneration, custom, info?.supportsAutoMode, mode) {
                                claudeCatalog = ai.antigem.data.local.RustPermissionManager.catalog(
                                    source = "claude",
                                    claudeContext = org.json.JSONObject()
                                        .put("currentMode", mode)
                                        .put("customProvider", custom)
                                        .put("supportsAutoMode", info?.supportsAutoMode == true)
                                )
                            }
                            permissionPreResolved = true
                            permissionOptions = claudeCatalog?.shortcuts.orEmpty().takeIf { info != null || custom }.orEmpty().mapNotNull { opt ->
                                val label = quickPermissionLabel(context, opt.kind) ?: return@mapNotNull null
                                ComposerPermissionOption(opt.id, label, opt.selected) {
                                    claudeBackend.setPermissionMode(opt.id)
                                }
                            }
                            if (levels.isEmpty() && info != null && !custom) {
                                additionalOptions = listOf(ComposerOptionGroup(
                                    title = stringResource(R.string.claude_chat_controls_thinking),
                                    options = listOf(
                                        ComposerTierOption("on", stringResource(R.string.agclio_composer_on), thinking) { claudeBackend.setThinking(true) },
                                        ComposerTierOption("off", stringResource(R.string.agclio_ui_off), !thinking) { claudeBackend.setThinking(false) }
                                    )
                                ))
                            }
                            LaunchedEffect(custom) {
                                if (!custom) viewModel.refreshClaudeChatAccount()
                            }
                        }
                        isPaseoChat -> {
                            val provider = paseoProviders.firstOrNull { it.id == (currentConv?.paseoProvider ?: paseoSelection.provider) }
                            val draft = currentConv?.id?.startsWith("paseo-draft:") == true
                            val native = key(currentConv?.id) {
                                val id = currentConv?.id
                                val focused = remember(viewModel, id) {
                                    viewModel.paseoBackend.sessionControls.map { it[id] }.distinctUntilChanged()
                                }
                                focused.collectAsStateWithLifecycle(initialValue = null).value
                            }
                            val modelId = if (draft) selectedModelId.ifBlank { paseoSelection.model.orEmpty() } else native?.model.orEmpty()
                            val model = provider?.models?.firstOrNull { it.id == modelId }
                            val thinkingId = if (draft) paseoSelection.thinkingOptionId.takeIf {
                                paseoSelection.provider == provider?.id && paseoSelection.model == modelId
                            } else native?.thinkingOptionId
                            val modeId = if (draft) paseoSelection.modeId.takeIf { paseoSelection.provider == provider?.id }
                                else native?.modeId
                            quotaWindows = emptyList()
                            workModes = emptyList()
                            tierOptions = model?.thinkingOptions.orEmpty().map { option ->
                                ComposerTierOption(option.id, option.label, option.id == thinkingId) {
                                    viewModel.paseoBackend.selectPaseoThinking(option.id)
                                }
                            }
                            permissionPreResolved = true
                            permissionOptions = provider?.modes.orEmpty().filter { draft || it.id in native?.availableModes.orEmpty() }.map { option ->
                                ComposerPermissionOption(option.id, option.label, option.id == modeId) {
                                    viewModel.paseoBackend.selectPaseoMode(option.id)
                                }
                            }
                            if (!draft && currentConv != null) {
                                val agentId = currentConv.id
                                additionalOptions = native?.options.orEmpty().mapNotNull { control ->
                                    val choices: List<Pair<Any, String>> = when (control.type) {
                                        "toggle" -> listOf(
                                            true to context.getString(R.string.agclio_composer_on),
                                            false to context.getString(R.string.agclio_ui_off)
                                        )
                                        "select" -> control.choices.map { it.value to it.label }
                                        else -> emptyList()
                                    }
                                    if (choices.isEmpty()) null else ComposerOptionGroup(control.label, choices.map { (value, label) ->
                                        ComposerTierOption(value.toString(), label, value == control.value) {
                                            viewModel.paseoBackend.selectSessionProviderOption(agentId, control.key, value)
                                        }
                                    })
                                }
                            }
                        }
                        isCodexChat -> {
                            val codexModels by codexBackend.availableModels.collectAsState()
                            val codexLimits by codexBackend.chatRateLimits.collectAsState()
                            val efforts by codexBackend.efforts.collectAsState()
                            val effort by codexBackend.effort.collectAsState()
                            val mode by codexBackend.permissionMode.collectAsState()
                            val codexSelected by codexBackend.selectedModelId.collectAsState()
                            val tierCatalog by codexBackend.nativeServiceTiers.collectAsState()
                            val tierChoice by codexBackend.nativeServiceTierChoice.collectAsState()
                            LaunchedEffect(Unit) {
                                if (codexModels.isEmpty()) codexBackend.refreshModels()
                                val id = currentConv?.id
                                if (id != null && codexBackend.nativeRuntimeId(id) != null)
                                    codexBackend.refreshFocusedNativeAccount(id)
                                else codexBackend.refreshRateLimits()
                            }
                            val plan by codexBackend.planMode.collectAsState()
                            workModes = listOf(
                                ComposerTierOption("inherit", "跟随会话", plan == null) { codexBackend.setPlanMode(null) },
                                ComposerTierOption("build", "Build", plan == false) { codexBackend.setPlanMode(false) },
                                ComposerTierOption("plan", "Plan", plan == true) { codexBackend.setPlanMode(true) }
                            )
                            quotaWindows = remember(codexLimits) {
                                ai.antigem.ui.codex.codexQuotaWindows(codexLimits)
                            }
                            tierOptions = efforts.map { e ->
                                ComposerTierOption(
                                    id = e,
                                    label = if (e.equals("medium", true)) "Med" else if (e.equals("xhigh", true)) "XHigh" else e.replaceFirstChar { it.uppercase() },
                                    selected = e == effort,
                                    onSelect = { codexBackend.selectEffort(e) }
                                )
                            }
                            val nativeMode = ai.antigem.data.agent.codex.CodexPreferences.nativeProfileId(mode)
                            val nativeNeedsReview = nativeMode != null && codexBackend.nativePermissionNeedsReview()
                            val selectedTier = tierChoice?.takeIf {
                                it.conversationId == currentConv?.id && it.modelId == codexSelected
                            }?.tierId.orEmpty()
                            val speedOptions = ai.antigem.ui.codex.codexServiceTierOptions(tierCatalog[codexSelected])
                            if (currentConv != null && speedOptions.isNotEmpty()) {
                                additionalOptions = listOf(ComposerOptionGroup("单轮速度",
                                    speedOptions.map { option ->
                                        val speedLabel = when (option.name) {
                                        "跟随会话" -> "跟随"
                                        "标准速度" -> "标准"
                                        else -> option.name
                                    }
                                    ComposerTierOption(option.id, speedLabel, option.id == selectedTier) {
                                            codexBackend.selectNativeServiceTier(option.id.ifBlank { null })
                                        }
                                    }))
                            }
                            permissionTitle = "权限"
                            val policyScope = rememberCoroutineScope()
                            var codexCatalog by remember(currentConv?.id, currentConv?.workingDirectory) {
                                mutableStateOf<ai.antigem.data.local.RustPermissionManager.CatalogResult?>(null)
                            }
                            LaunchedEffect(currentConv?.id, currentConv?.workingDirectory, rustHostGeneration, codexState, mode, nativeNeedsReview) {
                                val policy = codexBackend.nativePolicy().getOrNull()
                                if (policy == null) {
                                    codexCatalog = null
                                } else {
                                    val ctx = org.json.JSONObject()
                                        .put("currentMode", mode)
                                        .put("needsReview", nativeNeedsReview)
                                        .put("diagnostics", org.json.JSONArray(policy.diagnostics))
                                        .put(
                                            "restrictions",
                                            org.json.JSONObject().apply {
                                                policy.restrictions.forEach { (k, v) -> put(k, v) }
                                            }
                                        )
                                        .apply {
                                            policy.profiles?.let { list ->
                                                put(
                                                    "profiles",
                                                    org.json.JSONArray().apply {
                                                        list.forEach { p ->
                                                            put(
                                                                org.json.JSONObject()
                                                                    .put("id", p.id)
                                                                    .put("allowed", p.allowed)
                                                                    .apply { p.description?.let { put("description", it) } }
                                                            )
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    codexCatalog = ai.antigem.data.local.RustPermissionManager.catalog(
                                        source = "codex",
                                        codexContext = ctx
                                    )
                                }
                            }
                            val resolvedCodex = codexCatalog
                            permissionTitle = "下一轮权限"
                            permissionPreResolved = true
                            permissionOptions = (if (resolvedCodex != null && resolvedCodex.shortcuts.isNotEmpty()) listOf(
                                ComposerPermissionOption("inherit", "跟随", mode == "inherit") { codexBackend.setPermissionMode("inherit") }
                            ) else emptyList()) + resolvedCodex?.shortcuts.orEmpty().mapNotNull { opt ->
                                val label = quickPermissionLabel(context, opt.kind) ?: return@mapNotNull null
                                ComposerPermissionOption(
                                    id = opt.id,
                                    label = label,
                                    selected = opt.selected,
                                    onSelect = {
                                        if (resolvedCodex?.source == "codex-native") {
                                            policyScope.launch {
                                                codexBackend.setNativePermissionProfile(opt.id).onFailure {
                                                    showToast(it.message ?: "权限切换失败", ChatToastType.ERROR)
                                                }
                                            }
                                        } else {
                                            codexBackend.setPermissionMode(opt.id)
                                        }
                                    }
                                )
                            }
                        }
                        isOpenCodeChat -> {
                            val ocSelected by openCodeBackend.selectedModelId.collectAsState()
                            val variantsByModel by openCodeBackend.chatModelVariants.collectAsState()
                            val variant by openCodeBackend.variant.collectAsState()
                            val mode by openCodeBackend.permissionMode.collectAsState()
                            val variants = variantsByModel[ocSelected].orEmpty()
                            val activeWorkMode by openCodeBackend.agent.collectAsState()
                            val liveModes by openCodeBackend.chatAgents.collectAsState()
                            val availableModes = liveModes.map { it.id to it.name }
                            workModes = availableModes.map { (id, name) ->
                                ComposerTierOption(id, name.replaceFirstChar { it.uppercase() }, id == activeWorkMode) {
                                    openCodeBackend.selectAgent(id)
                                }
                            }
                            quotaWindows = emptyList()
                            tierOptions = if (variants.isEmpty()) emptyList() else listOf(
                                ComposerTierOption("default-model-variant", "默认", variant == null) {
                                    openCodeBackend.setVariant(null)
                                }
                            ) + variants.map { v ->
                                val label = when (v.lowercase()) {
                                    "none" -> "关闭"
                                    "low" -> "Low"
                                    "medium" -> "Medium"
                                    "high" -> "High"
                                    "xhigh" -> "XHigh"
                                    else -> v.replaceFirstChar { it.uppercase() }
                                }
                                ComposerTierOption(
                                    id = v,
                                    label = label,
                                    selected = v == variant,
                                    onSelect = { openCodeBackend.setVariant(v) }
                                )
                            }
                            permissionSource = "opencode"
                            permissionTitle = when (mode) {
                                "" -> "权限 · 待同步"
                                "custom" -> "权限 · 自定义"
                                else -> "权限"
                            }
                            permissionOptions = listOf(
                                ai.antigem.data.agent.opencode.OpenCodePreferences.MODE_ASK,
                                ai.antigem.data.agent.opencode.OpenCodePreferences.MODE_DEFAULT,
                                ai.antigem.data.agent.opencode.OpenCodePreferences.MODE_AUTO
                            ).map { m ->
                                ComposerPermissionOption(
                                    id = m,
                                    label = m,
                                    selected = m == mode,
                                    onSelect = { openCodeBackend.setPermissionMode(m) }
                                )
                            }
                        }
                        isAgyAcp -> {
                            // An ACP draft has no native session options yet. Do not show Hub controls.
                            quotaWindows = emptyList()
                            workModes = emptyList()
                            tierOptions = emptyList()
                            permissionOptions = emptyList()
                        }
                        else -> {
                            // Native Antigravity (AGY)
                            val agyModels by viewModel.agyBackend.enabledModels.collectAsState()
                            val quotaSummary by viewModel.quotaSummary.collectAsState()
                            val hubSettings by viewModel.securityManager.globalSecuritySettings.collectAsState()
                            val hubProjects by viewModel.securityManager.projectsList.collectAsState()
                            val securityHub = ai.antigem.data.preferences.AuthPreferences.currentHubUrl
                            val project = remember(hubProjects, hubSettings, currentConv, securityHub, rustHostGeneration) { viewModel.securityManager.projectFor(currentConv) }
                            LaunchedEffect(currentConv?.id, securityHub, rustHostGeneration) { viewModel.securityManager.loadSecurityAndProjectSettings() }
                            val families = remember(agyModels) { ai.antigem.ui.models.groupModelsByBaseName(agyModels) }
                            val activeFamily = remember(families, selectedModelId) {
                                families.firstOrNull { f -> f.variants.any { it.model.id == selectedModelId } }
                            }
                            val variants = remember(activeFamily) {
                                activeFamily?.variants?.sortedBy { ai.antigem.ui.models.tierRank(it.tierLabel) }.orEmpty()
                            }
                            workModes = emptyList()
                            val agyGroups = remember(quotaSummary) {
                                ai.antigem.domain.model.AgyQuotaGroups.groups(quotaSummary)
                            }
                            remember(context) { ai.antigem.domain.model.ModelGroupPrefs.init(context) }
                            val overrides by ai.antigem.domain.model.ModelGroupPrefs
                                .overrides(ai.antigem.domain.model.QuotaAgent.AGY).collectAsState()
                            // Use the same family key and user overrides as the full model picker.
                            val quotaModel = activeFamily?.variants?.firstOrNull()?.model
                                ?: agyModels.firstOrNull { it.id == selectedModelId }
                                ?: currentModel
                            val activeGroup = remember(agyGroups, quotaModel, overrides) {
                                ai.antigem.domain.model.AgyQuotaGroups.groupOf(quotaModel, agyGroups, overrides)
                            }
                            quotaWindows = remember(activeGroup, currentQuota) {
                                val list = activeGroup?.headerWindows.orEmpty().toMutableList()
                                if (list.isEmpty()) {
                                    currentQuota?.remainingFraction?.let { frac ->
                                        list.add(
                                            ai.antigem.domain.model.QuotaWindowUi(
                                                label = "5 小时",
                                                remaining = frac,
                                                resetIso = currentQuota.resetTime,
                                                countdown = currentQuota.resetCountdown
                                            )
                                        )
                                    }
                                    currentQuota?.weeklyRemainingFraction?.let { frac ->
                                        list.add(
                                            ai.antigem.domain.model.QuotaWindowUi(
                                                label = "7 天",
                                                remaining = frac,
                                                countdown = currentQuota.weeklyResetCountdown
                                            )
                                        )
                                    }
                                }
                                list
                            }
                            tierOptions = if (variants.size > 1) {
                                variants.map { v ->
                                    ComposerTierOption(
                                        id = v.model.id,
                                        label = v.tierLabel.ifBlank { v.model.displayName },
                                        selected = v.model.id == selectedModelId,
                                        onSelect = { viewModel.selectModel(v.model.id) }
                                    )
                                }
                            } else emptyList()
                            val securityReady = viewModel.agyBackend.canConfigureConversationSecurity(currentConv)
                            val global = hubSettings.takeIf { securityReady }
                            val manager = viewModel.securityManager
                            val command = project?.autoExecutionPolicy ?: global?.autoExecutionPolicy
                            val fileAccess = project?.fileAccessPolicy ?: global?.nonWorkspaceFileAccessPolicy
                            val review = project?.artifactReviewMode ?: global?.artifactReviewMode
                            val inherited = project?.isInheritingGlobal == true
                            var agyCatalog by remember(currentConv?.id, securityHub, project?.id) {
                                mutableStateOf<ai.antigem.data.local.RustPermissionManager.CatalogResult?>(null)
                            }
                            // A review-only change must not rebuild the permission selector.
                            LaunchedEffect(currentConv?.id, securityHub, project?.id, rustHostGeneration,
                                global != null, command, fileAccess, inherited) {
                                agyCatalog = if (global == null) null else {
                                    ai.antigem.data.local.RustPermissionManager.catalog(
                                        source = "agy-hub",
                                        agyHubContext = org.json.JSONObject()
                                            .put("hasGlobal", true)
                                            .put("hasProject", project != null)
                                            .put("inherited", inherited)
                                            .apply {
                                                command?.let { put("autoExecutionPolicy", it) }
                                                fileAccess?.let { put("fileAccessPolicy", it) }
                                            }
                                    )
                                }
                            }
                            permissionPreResolved = true
                            val customPreset = agyCatalog?.customPreset == true
                            permissionTitle = if (project != null) {
                                if (customPreset) "权限 · 自定义" else "权限"
                            } else {
                                if (customPreset) "权限 · 全局自定义" else "权限 · 全局"
                            }
                            permissionOptions = agyCatalog?.shortcuts.orEmpty().takeIf { securityReady }.orEmpty().mapNotNull { opt ->
                                val label = if (opt.id == "wide") "手动·全盘" else quickPermissionLabel(context, opt.kind) ?: return@mapNotNull null
                                ComposerPermissionOption(opt.id, label, opt.selected,
                                    onSelectWithResult = { done ->
                                        if (viewModel.agyBackend.canConfigureConversationSecurity(currentConv) &&
                                            securityHub == ai.antigem.data.preferences.AuthPreferences.currentHubUrl)
                                            manager.applySecurityPreset(project, opt.id, done)
                                        else done(false)
                                    }
                                )
                            }
                            if (global != null && review != null) {
                                additionalOptions = listOf(ComposerOptionGroup("审阅", listOf(
                                    "ARTIFACT_REVIEW_MODE_ALWAYS" to "询问",
                                    "ARTIFACT_REVIEW_MODE_AUTO" to "智能",
                                    "ARTIFACT_REVIEW_MODE_TURBO" to "自动"
                                ).map { (id, label) ->
                                    ComposerTierOption(id, label, review == id,
                                        onSelectWithResult = { done ->
                                            if (!viewModel.agyBackend.canConfigureConversationSecurity(currentConv) ||
                                                securityHub != ai.antigem.data.preferences.AuthPreferences.currentHubUrl) done(false)
                                            else if (project != null) manager.updateProjectReview(project, id, done)
                                            else manager.updateGlobalArtifactReviewMode(id, done)
                                        }
                                    )
                                }))
                            }
                            LaunchedEffect(Unit) { viewModel.refreshQuotas(force = true, showToastFeedback = false) }
                        }
                    }

                    // Execution owner is distinct from native Build/Plan and other Agent modes.
                    val teamSwitchScope = rememberCoroutineScope()
                    var switchingTeam by remember(activeConversationKey) { mutableStateOf(false) }
                    fun canSwitchOwner(): Boolean {
                        if (inputState.text.isNotBlank() || attachments.isNotEmpty() || isUploadingAttachment) {
                            showToast("请先清空或发送当前草稿，再切换运行方式。", ChatToastType.INFO)
                            return false
                        }
                        return !switchingTeam
                    }
                    val executionModes = buildList {
                        if (!isPaseoChat || primaryAgent != null) {
                            add(ComposerTierOption("native-solo", "Solo", !isPaseoChat && !isSiwc) {
                                if (canSwitchOwner()) {
                                    if (isPaseoChat) {
                                        if (viewModel.leaveTeamMode(currentConv?.id)) callbacks.onSetModelPopoverOpen(false)
                                    } else if (isSiwc && primaryAgent != null) {
                                        viewModel.startNewChat(primaryAgent)
                                        callbacks.onSetModelPopoverOpen(false)
                                    }
                                }
                            })
                        }
                        if (isPaseoChat || teamSupported && currentConv?.isCloud != true) {
                            add(ComposerTierOption("paseo-team", if (switchingTeam) "Team…" else "Team", isPaseoChat) {
                                if (canSwitchOwner() && primaryAgent != null) {
                                    switchingTeam = true
                                    teamSwitchScope.launch {
                                        try {
                                            if (viewModel.enterTeamMode(currentConv?.id, primaryAgent,
                                                    if (isSiwc) "" else selectedModelId)) {
                                                callbacks.onSetModelPopoverOpen(false)
                                            }
                                        } finally {
                                            switchingTeam = false
                                        }
                                    }
                                }
                            })
                        }
                        add(ComposerTierOption("siwc-chat", "ChatGPT", isSiwc) {
                            if (canSwitchOwner()) {
                                callbacks.onSetModelPopoverOpen(false)
                                callbacks.onPickSiwc()
                            }
                        })
                    }

                    val shortcutOptions = if (permissionPreResolved) {
                        permissionOptions
                    } else {
                        rememberRustPermissionShortcuts(
                            source = permissionSource,
                            nativeOptions = permissionOptions,
                        )
                    }
                    ComposerModelCardPopover(
                        currentModel = currentModel,
                        composerWidth = with(LocalDensity.current) { composerWidthPx.toDp() },
                        anchor = activeModelAnchor,
                        quotaWindows = quotaWindows.takeIf { state.showModelQuota }.orEmpty(),
                        quotaSections = quotaSections.takeIf { state.showModelQuota }.orEmpty(),
                        quotaLoading = state.showModelQuota && hasBackendControls && chatControlQuota?.loading == true,
                        quotaError = chatControlQuota?.error.takeIf { state.showModelQuota && hasBackendControls },
                        executionModes = executionModes,
                        workModes = if (isPaseoChat || isSiwc) emptyList() else workModes,
                        tierOptions = tierOptions,
                        permissionOptions = shortcutOptions,
                        permissionTitle = permissionTitle,
                        additionalOptions = additionalOptions,
                        onOpenFullPicker = { callbacks.onOpenModelSelector() },
                        onDismiss = { callbacks.onSetModelPopoverOpen(false) },
                    )
                }

}
