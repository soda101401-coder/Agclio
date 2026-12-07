@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class
)

package ai.antigem.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import ai.antigem.data.agent.AgentControlCategory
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer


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
    val enabledModels: List<AiModel>,
    val navStyle: ai.antigem.data.preferences.ChatNavStyle,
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
    val onSetModelPopoverOpen: (Boolean) -> Unit = {},
    val onOpenAttachmentSelector: () -> Unit,
    val onOpenStopConfirm: () -> Unit,
    val onSetPaseoDelegateParent: (String?) -> Unit,
    val onSetPaseoFoldOverride: (Boolean?) -> Unit,
    val onSetPaseoTurnBehavior: (String) -> Unit,
    val onSetExpandedToolRuns: (Set<String>) -> Unit,
    val onUserSentMessage: () -> Unit,
    val onOpenChatTelemetry: () -> Unit = {},
    val onOpenTerminal: () -> Unit = {},
    val onOpenCodexGoal: () -> Unit = {}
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
    timelineState: ChatTimelineUiState,
    timelineCallbacks: ChatTimelineCallbacks,
    composerWidthPx: Int,
    onComposerWidthChanged: (Int) -> Unit,
    onAttachmentAnchorChanged: (IntRect) -> Unit,
    onTurnStatusChanged: (AgentRunSnapshot?, Boolean) -> Unit,
    onDockedQuestionChanged: (String?) -> Unit,
    workspacePicker: @Composable (onDismiss: () -> Unit) -> Unit
) {
    val context = LocalContext.current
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

    val isUploadingAttachment by viewModel.isUploadingAttachment.collectAsStateWithLifecycle()
    val attachmentIds = remember(state.attachments) { state.attachments.mapTo(HashSet()) { it.id } }
    val attachmentProgress = if (attachmentIds.isEmpty()) emptyMap() else key(state.currentConv?.id, attachmentIds) {
        val focusedProgress = remember(viewModel, attachmentIds) {
            viewModel.attachmentProgress.map { progress -> progress.filterKeys { it in attachmentIds } }.distinctUntilChanged()
        }
        focusedProgress.collectAsStateWithLifecycle(initialValue = emptyMap()).value
    }

    val currentConv = state.currentConv
    val activeControls = state.routedControls?.takeIf { it.conversationId == currentConv?.id }
    val acpComposer = if (currentConv?.acpProvider != null) key(currentConv.id) {
        val id = currentConv.id
        val focused = remember(viewModel, id) {
            viewModel.activeAcp.map { session ->
                session?.takeIf { it.transcript.conversation.id == id }?.let {
                    Triple(it.elicitations.firstOrNull(), it.transcript.conversation.sessionId, it.transcript.runtimeId to it.error)
                }
            }.distinctUntilChanged()
        }
        focused.collectAsStateWithLifecycle(initialValue = null).value
    } else null
    val hasBackendControls = activeControls != null || currentConv?.acpProvider != null
    val messages = state.messages
    val attachments = state.attachments
    val queuedMessages by viewModel.queuedMessages.collectAsStateWithLifecycle()
    val chatSubagents = state.chatSubagents
    val claudeChatState = state.claudeChatState
    val claudeState = state.claudeState
    val openCodeState = state.openCodeState
    val codexState = state.codexState
    val paseoTurnBehavior = state.paseoTurnBehavior
    val shouldFoldTools = state.shouldFoldTools
    val activeConversationKey = state.activeConversationKey
    val latestConversationKey by rememberUpdatedState(activeConversationKey)
    val systemConnectionState = state.systemConnectionState
    val isClaudeChat = state.isClaudeChat
    val isOpenCodeChat = state.isOpenCodeChat
    val isCodexChat = state.isCodexChat
    val isPaseoChat = state.isPaseoChat
    val isReadOnlyChat = state.isReadOnlyChat
    val isActivelyRunning = state.isActivelyRunning
    val isBackgroundActive = state.isBackgroundActive
    // Cloud inference is selectable independently of local CLI connectivity.
    LaunchedEffect(isReadOnlyChat) {
        if (isReadOnlyChat) callbacks.onSetModelPopoverOpen(false)
    }

    val openClaudeSetup = callbacks.openClaudeSetup
    val handleClaudeCommand = callbacks.handleClaudeCommand
    val handleCodexCommand = callbacks.handleCodexCommand
    fun showToast(message: String, type: ChatToastType? = null) = callbacks.showToast(message, type)
    val requestPhase = AgentComposerRequests(
        viewModel = viewModel,
        state = state,
        activeControls = activeControls,
        acpQuestion = acpComposer?.first,
        acpSessionId = acpComposer?.second,
        onDockedQuestionChanged = onDockedQuestionChanged,
    )

                if (isOpenCodeChat && !isReadOnlyChat) {
                    val focusedInteractions = remember(openCodeBackend, currentConv?.id) {
                        val id = currentConv?.id
                        openCodeBackend.childInteractions.map { requests ->
                            requests.filter { it.parentId == id }
                        }.distinctUntilChanged()
                    }
                    val childInteractions by focusedInteractions.collectAsStateWithLifecycle(initialValue = emptyList())
                    childInteractions.forEach { request ->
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
                        expanded = state.claudeStartup != null
                    ) {
                        ai.antigem.ui.claude.ClaudeStartupNotice(state.claudeStartup ?: "")
                    }
                    if (messages.isNotEmpty() && !state.serverRestarting) {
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
                if (hasBackendControls && !isReadOnlyChat) {
                    val acpError = acpComposer?.third?.second
                    activeControls?.takeIf { it.connection != ai.antigem.data.agent.AgentConnection.READY }?.let { controls ->
                        AgentConnectionStrip(
                            agent = currentConv?.agent ?: state.draftAgent,
                            connection = controls.connection,
                            connectionError = acpError,
                            onConnect = viewModel::reconnectChatControls,
                        )
                    }
                }

                // an Antigravity cloud chat: its project, web preview, run a command, the chat on the web
                if (state.isAgyChat && currentConv?.isCloud == true) {
                    ai.antigem.ui.cloud.CloudChatStrip(
                        projectName = state.cloudProjects.firstOrNull { it.id == currentConv?.cloudProjectId }?.name,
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
                val showBottomWorkspace = state.navStyle.usesBottomWorkspace && !isReadOnlyChat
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
                        requestPhase != null -> requestPhase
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
                SideEffect { onTurnStatusChanged(visibleRunSnapshot, separateWorkspace && visibleRunSnapshot != null) }

                val workspaceLabel = stringResource(R.string.project_sidebar_select_project)
                val cloudLabel = stringResource(R.string.main_ui_cloud)
                val bottomWorkspaceName = when {
                    currentConv?.isCloud == true -> ai.antigem.data.agent.agy.AgyCloud.projectName(currentConv.cloudProjectId) ?: cloudLabel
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
                    isOnline = if (hasBackendControls) activeControls?.canSend == true else if (isPaseoChat) state.paseoConnected else if (isCodexChat) codexState.isComposerOnline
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
                    } else if (state.agyNotInstalled) stringResource(R.string.upgrade_201_chat_antigravity_not_installed)
                    else stringResource(R.string.chat_screen_server_is_offline_start_the_server_to),
                    selectedModel = state.currentModel,
                    quota = if (state.showModelQuota) state.currentQuota else null,
                    showModelSelector = true,
                    separateWorkspace = separateWorkspace,
                    workspaceStatus = when {
                        separateWorkspace && visibleRunSnapshot != null -> {
                            {
                                ExecutionStatusPopover(
                                    snapshot = visibleRunSnapshot,
                                    viewModel = viewModel,
                                    timelineState = timelineState,
                                    timelineCallbacks = timelineCallbacks,
                                    onOpenTelemetry = callbacks.onOpenChatTelemetry,
                                    compact = true,
                                    showGoal = state.isCodexChat,
                                    showNativePlan = !state.isCodexChat
                                )
                            }
                        }
                        separateWorkspace && state.isCodexChat && state.currentConv != null -> {
                            {
                                val convId = state.currentConv.id
                                val goalSnapshot by viewModel.codexBackend.goal.collectAsState()
                                var goalAnchor by remember { mutableStateOf<IntRect?>(null) }
                                var goalExpanded by remember(convId) { mutableStateOf(false) }
                                val goalTransition = remember { androidx.compose.animation.core.MutableTransitionState(false) }
                                LaunchedEffect(goalExpanded) { goalTransition.targetState = goalExpanded }
                                LaunchedEffect(convId) {
                                    viewModel.codexBackend.goalAction("status", quiet = true)
                                }
                                val activeGoal = goalSnapshot?.takeIf { it.threadId == convId }
                                Box {
                                    ExecutionGoalCapsule(
                                        goal = activeGoal,
                                        expanded = goalExpanded,
                                        modifier = Modifier.dsReportButtonAnchor { goalAnchor = it },
                                        onClick = { goalExpanded = !goalExpanded }
                                    )
                                    val anchor = goalAnchor
                                    if (anchor != null && (goalExpanded || goalTransition.currentState || !goalTransition.isIdle)) {
                                        DsButtonAnchoredPopup(
                                            anchor = anchor,
                                            onDismissRequest = { goalExpanded = false },
                                            horizontalAlignment = Alignment.End
                                        ) {
                                            DsAnchoredPopupMotion(
                                                visibleState = goalTransition,
                                                origin = androidx.compose.ui.graphics.TransformOrigin(0.85f, 1f)
                                            ) {
                                                ai.antigem.ui.designsystem.DsFloatingPopover(
                                                    modifier = Modifier
                                                        .widthIn(min = 280.dp, max = 356.dp)
                                                        .heightIn(max = 420.dp),
                                                    contentPadding = PaddingValues(0.dp),
                                                    cornerRadius = AntiGemDesign.radii.popover,
                                                    backdrop = true
                                                ) {
                                                    CodexGoalCardContent(
                                                        backend = viewModel.codexBackend,
                                                        conversationId = convId,
                                                        onDismiss = { goalExpanded = false }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        separateWorkspace && !state.isCodexChat && state.currentConv != null -> {
                            val latestPlan = remember(state.messages) {
                                state.messages.asReversed().firstNotNullOfOrNull { msg ->
                                    msg.structuredBlocks.asReversed()
                                        .filterIsInstance<ai.antigem.domain.model.StructuredBlock.PlanProgress>()
                                        .firstOrNull { it.steps.isNotEmpty() || it.markdownSummary.isNotBlank() }
                                }
                            }
                            if (latestPlan != null) {
                                {
                                    val convId = state.currentConv.id
                                    var planAnchor by remember { mutableStateOf<IntRect?>(null) }
                                    var planExpanded by remember(convId) { mutableStateOf(false) }
                                    val planTransition = remember { androidx.compose.animation.core.MutableTransitionState(false) }
                                    LaunchedEffect(planExpanded) { planTransition.targetState = planExpanded }
                                    Box {
                                        ExecutionPlanCapsule(
                                            plan = latestPlan,
                                            expanded = planExpanded,
                                            modifier = Modifier.dsReportButtonAnchor { planAnchor = it },
                                            onClick = { planExpanded = !planExpanded }
                                        )
                                        val anchor = planAnchor
                                        if (anchor != null && (planExpanded || planTransition.currentState || !planTransition.isIdle)) {
                                            DsButtonAnchoredPopup(
                                                anchor = anchor,
                                                onDismissRequest = { planExpanded = false },
                                                horizontalAlignment = Alignment.End
                                            ) {
                                                DsAnchoredPopupMotion(
                                                    visibleState = planTransition,
                                                    origin = androidx.compose.ui.graphics.TransformOrigin(0.85f, 1f)
                                                ) {
                                                    ai.antigem.ui.designsystem.DsFloatingPopover(
                                                        modifier = Modifier
                                                            .widthIn(min = 280.dp, max = 356.dp)
                                                            .heightIn(max = 420.dp),
                                                        contentPadding = PaddingValues(AntiGemDesign.spacing.sm),
                                                        cornerRadius = AntiGemDesign.radii.popover,
                                                        backdrop = true
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .fillMaxWidth()
                                                                .verticalScroll(rememberScrollState())
                                                        ) {
                                                            ai.antigem.ui.components.PlanProgressCard(block = latestPlan)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else null
                        }
                        else -> null
                    },
                    workspaceAction = if (showBottomWorkspace) {
                        {
                            val workspaceDotInteraction = remember { MutableInteractionSource() }
                            val workspaceNameInteraction = remember { MutableInteractionSource() }
                            val dotPressed by workspaceDotInteraction.collectIsPressedAsState()
                            val namePressed by workspaceNameInteraction.collectIsPressedAsState()
                            val capsulePressed = dotPressed || namePressed
                            val reducedMotion = AntiGemDesign.reducedMotion
                            val capsuleScale by animateFloatAsState(
                                targetValue = if (capsulePressed && !reducedMotion) 0.98f else 1f,
                                animationSpec = if (reducedMotion) snap() else AppMotion.Springs.pressFeedback(),
                                label = "workspace_capsule_scale"
                            )
                            val capsuleOverlayAlpha by animateFloatAsState(
                                targetValue = if (capsulePressed) 0.055f else 0f,
                                animationSpec = AppMotion.standardTween(
                                    durationMillis = if (capsulePressed) 60 else 140,
                                    reducedMotion = reducedMotion
                                ),
                                label = "workspace_capsule_highlight"
                            )
                            Box {
                                Surface(
                                    modifier = Modifier
                                        .dsReportButtonAnchor { workspaceAnchor = it }
                                        .graphicsLayer {
                                            scaleX = capsuleScale
                                            scaleY = capsuleScale
                                        },
                                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                                    color = ai.antigem.ui.designsystem.dsMaterialCardColor(
                                        if (workspaceExpanded) MaterialTheme.colorScheme.surfaceContainerHigh
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    ),
                                    border = BorderStroke(AntiGemDesign.borders.hairline,
                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .heightIn(min = 32.dp)
                                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = capsuleOverlayAlpha)),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (showLocalRuntime) {
                                            WorkspaceRuntimeDot(
                                                runtimeId = workspaceRuntimeId,
                                                interactionSource = workspaceDotInteraction
                                            ) {
                                                focusManager.clearFocus(force = true)
                                                keyboardController?.hide()
                                                workspaceExpanded = !workspaceExpanded || !workspaceRuntimeTab
                                                workspaceRuntimeTab = true
                                            }
                                        }
                                        Row(
                                            Modifier.weight(1f, fill = false).heightIn(min = 32.dp)
                                                .clickable(
                                                    interactionSource = workspaceNameInteraction,
                                                    indication = null
                                                ) {
                                                    focusManager.clearFocus(force = true)
                                                    keyboardController?.hide()
                                                    workspaceExpanded = !workspaceExpanded || workspaceRuntimeTab
                                                    workspaceRuntimeTab = false
                                                }
                                                .graphicsLayer { alpha = if (namePressed) 0.68f else 1f }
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
                                usage = state.paseoChatUsage,
                                onUsage = callbacks.onOpenChatTelemetry,
                                foldCompletedSteps = shouldFoldTools,
                                onToggleCompletedSteps = if (messages.isEmpty()) null else {
                                    {
                                        callbacks.onSetPaseoFoldOverride(!shouldFoldTools)
                                        callbacks.onSetExpandedToolRuns(emptySet())
                                    }
                                },
                                onDelegate = currentConv?.id?.takeIf { state.paseoConnected && !it.startsWith("paseo-draft:") }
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
                        if (isClaudeChat && attachments.any { a ->
                                a.isAudio || a.mimeType?.startsWith("audio/") == true || a.mimeType?.startsWith("video/") == true
                            }) {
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

    ChatComposerModelControls(
        viewModel = viewModel,
        inputState = inputState,
        state = state,
        callbacks = callbacks,
        composerWidthPx = composerWidthPx,
        activeModelAnchor = modelAnchor,
        activeControls = activeControls,
        hasBackendControls = hasBackendControls,
        isUploadingAttachment = isUploadingAttachment,
    )
}

private val ai.antigem.data.agent.codex.CodexState.isComposerOnline: Boolean
    get() = this != ai.antigem.data.agent.codex.CodexState.OFFLINE &&
        this != ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED &&
        this != ai.antigem.data.agent.codex.CodexState.DISABLED &&
        this != ai.antigem.data.agent.codex.CodexState.OUTDATED

private fun ai.antigem.data.agent.AgentControl.toComposerGroup(
    context: android.content.Context,
    pending: ConfirmedComposerChoice? = null,
    select: (String, String) -> Unit,
): ComposerOptionGroup {
    val display = ai.antigem.ui.components.AgentControlText.localize(context, this)
    return ComposerOptionGroup(semantic, display.label, display.composerChoices(pending?.target, pending?.inFlight).map { choice ->
        ComposerControlOption(choice.id, choice.displayLabel, choice.id == selectedId,
            requested = pending?.target == choice.id,
            confirmedWrite = confirmedWrite,
            confirming = pending?.inFlight != null,
            description = choice.description.ifBlank { display.description }) {
            select(id, choice.id)
        }
    }, advanced = placement == ai.antigem.data.agent.AgentControlPlacement.MORE ||
        semantic !in setOf(
            ai.antigem.data.agent.AgentControlCategory.MODE,
            ai.antigem.data.agent.AgentControlCategory.REASONING,
            ai.antigem.data.agent.AgentControlCategory.PERMISSION,
            ai.antigem.data.agent.AgentControlCategory.SPEED,
        ), id = id, type = type)
}

private enum class ComposerControlSource {
    UNAVAILABLE, ROUTED, NATIVE_OPTIONS, AGY_ACP_DRAFT
}

private fun composerControlSource(
    activeControls: ai.antigem.data.agent.AgentChatControls?,
    hasBackendControls: Boolean,
    modelControlsReady: Boolean,
    isAgyAcp: Boolean,
    hasNativeOptions: Boolean,
): ComposerControlSource = when {
    !modelControlsReady -> ComposerControlSource.UNAVAILABLE
    hasBackendControls -> if (activeControls == null) ComposerControlSource.UNAVAILABLE else ComposerControlSource.ROUTED
    isAgyAcp -> ComposerControlSource.AGY_ACP_DRAFT
    hasNativeOptions -> ComposerControlSource.NATIVE_OPTIONS
    else -> ComposerControlSource.UNAVAILABLE
}

/** Independent composition scope for the model card and native control projections. */
@Composable
private fun ChatComposerModelControls(
    viewModel: ChatViewModel,
    inputState: TextFieldState,
    state: ChatComposerUiState,
    callbacks: ChatComposerCallbacks,
    composerWidthPx: Int,
    activeModelAnchor: IntRect?,
    activeControls: ai.antigem.data.agent.AgentChatControls?,
    hasBackendControls: Boolean,
    isUploadingAttachment: Boolean,
) {
    if (!state.isModelPopoverOpen || state.isReadOnlyChat || composerWidthPx <= 0 || activeModelAnchor == null) return
    val chatControlQuota = if (hasBackendControls && state.showModelQuota)
        viewModel.activeChatQuota.collectAsStateWithLifecycle().value else null
    val context = LocalContext.current
    val currentConv = state.currentConv
    val draftAgent = state.draftAgent
    val selectedModelId = state.selectedModelId
    val currentModel = state.currentModel
    val isPaseoChat = state.isPaseoChat
    val codexState = state.codexState
    fun showToast(message: String, type: ChatToastType? = null) = callbacks.showToast(message, type)
    val modelControlsReady = !state.serverRestarting && when {
        hasBackendControls -> activeControls?.connection == ai.antigem.data.agent.AgentConnection.READY
        isPaseoChat -> state.paseoConnected
        state.isClaudeChat -> state.claudeChatState == ai.antigem.data.agent.claude.ClaudeStatus.READY
        state.isCodexChat -> codexState.isComposerOnline &&
            codexState != ai.antigem.data.agent.codex.CodexState.SIGNED_OUT
        state.isOpenCodeChat -> !state.openCodeState.isBlocking
        else -> !state.agyNotInstalled && state.systemConnectionState.canSend
    }
    val primaryAgent = when {
        isPaseoChat -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider)
        else -> currentConv?.agent ?: draftAgent
    }
    val teamSupported = primaryAgent?.let { ai.antigem.data.agent.paseo.teamProviderId(it) } != null
    val isAgyAcp = currentConv?.acpProvider == "agy" ||
        (currentConv == null && primaryAgent == AgentKind.AGY &&
            !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
            ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp")
    val nativeOptionsBackend = viewModel.nativeChatOptionsBackend(currentConv, draftAgent)
    val source = composerControlSource(activeControls, hasBackendControls, modelControlsReady, isAgyAcp,
        nativeOptionsBackend != null)
    val sections = when (source) {
        ComposerControlSource.UNAVAILABLE, ComposerControlSource.AGY_ACP_DRAFT -> ComposerCardSections()
        ComposerControlSource.ROUTED -> routedComposerSections(viewModel, state, checkNotNull(activeControls), chatControlQuota)
        ComposerControlSource.NATIVE_OPTIONS -> nativeComposerSections(
            viewModel, checkNotNull(nativeOptionsBackend), currentConv?.id, currentModel, selectedModelId, state.showModelQuota)
    }

    // Execution owner is distinct from native Build/Plan and other Agent modes.
    val teamSwitchScope = rememberCoroutineScope()
    var switchingTeam by remember(state.activeConversationKey) { mutableStateOf(false) }
    fun canSwitchOwner(): Boolean {
        if (inputState.text.isNotBlank() || state.attachments.isNotEmpty() || isUploadingAttachment) {
            showToast("请先清空或发送当前草稿，再切换运行方式。", ChatToastType.INFO)
            return false
        }
        return !switchingTeam
    }
    val executionModes = buildList {
        if (!isPaseoChat || primaryAgent != null) {
            add(ComposerControlOption("native-solo", "Solo", !isPaseoChat) {
                if (canSwitchOwner() && isPaseoChat) {
                    if (viewModel.leaveTeamMode(currentConv?.id)) callbacks.onSetModelPopoverOpen(false)
                }
            })
        }
        if (isPaseoChat || teamSupported && currentConv?.isCloud != true) {
            add(ComposerControlOption("paseo-team", if (switchingTeam) "Team…" else "Team", isPaseoChat) {
                if (canSwitchOwner() && primaryAgent != null) {
                    switchingTeam = true
                    teamSwitchScope.launch {
                        try {
                            if (viewModel.enterTeamMode(currentConv?.id, primaryAgent, selectedModelId)) {
                                callbacks.onSetModelPopoverOpen(false)
                            }
                        } finally {
                            switchingTeam = false
                        }
                    }
                }
            })
        }
    }

    // Keep selectedModelId out of the popover key so switching reasoning tiers
    // (including AGY Hub model-variant tiers) preserves DsSlidingSelector spring
    // animations instead of tearing down and recreating the popup on every slide.
    androidx.compose.runtime.key(state.activeConversationKey, source, nativeOptionsBackend) {
    ComposerModelCardPopover(
        currentModel = currentModel,
        composerWidth = with(LocalDensity.current) { composerWidthPx.toDp() },
        anchor = activeModelAnchor,
        quotaWindows = sections.quotaWindows.takeIf { state.showModelQuota }.orEmpty(),
        quotaSections = sections.quotaSections.takeIf { state.showModelQuota }.orEmpty(),
        quotaLoading = state.showModelQuota && hasBackendControls && chatControlQuota?.loading == true,
        quotaError = chatControlQuota?.error.takeIf { state.showModelQuota && hasBackendControls },
        executionModes = executionModes,
        controlGroups = sections.controlGroups,
        onOpenFullPicker = { callbacks.onOpenModelSelector() },
        onDismiss = { callbacks.onSetModelPopoverOpen(false) },
    )
    }
}

/** One immutable presentation of the existing model card; native state remains in its backend. */
private data class ComposerCardSections(
    val quotaWindows: List<ai.antigem.domain.model.QuotaWindowUi> = emptyList(),
    val quotaSections: List<Pair<String, List<ai.antigem.domain.model.QuotaWindowUi>>> = emptyList(),
    val controlGroups: List<ComposerOptionGroup> = emptyList(),
)

@Composable
private fun routedComposerSections(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    controls: ai.antigem.data.agent.AgentChatControls,
    chatControlQuota: ai.antigem.data.agent.AgentQuotaStatus?,
): ComposerCardSections {
    val quotaSections = if (!state.showModelQuota || chatControlQuota == null) emptyList() else {
        val observed = chatControlQuota.observedAtMs
        var quotaNow by remember(observed) { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(observed) {
            if (observed == null || chatControlQuota.nativeBuckets.isEmpty()) return@LaunchedEffect
            quotaNow = System.currentTimeMillis()
            while (quotaNow - observed <= 300_000L) {
                delay(1000)
                quotaNow = System.currentTimeMillis()
            }
        }
        chatControlQuota.displayGroups(quotaNow).map { group ->
            group.label to group.windows.map { window ->
                ai.antigem.domain.model.QuotaWindowUi(window.label, window.remaining, window.resetIso, oneDecimal = true)
            }
        }
    }
    val context = LocalContext.current
    val controlGroups = remember(controls.options, controls.conversationId, context, viewModel) {
        controls.options.filter { it.isChatControl }.map { option ->
            option.toComposerGroup(context) { id, choice ->
                viewModel.selectChatOption(id, choice, controls.conversationId)
            }
        }
    }
    LaunchedEffect(controls.conversationId, state.showModelQuota) {
        if (state.showModelQuota) viewModel.refreshChatControlQuota()
    }
    return ComposerCardSections(quotaSections = quotaSections, controlGroups = controlGroups)
}

@Composable
private fun nativeComposerSections(
    viewModel: ChatViewModel,
    backend: ai.antigem.data.agent.AgentChatOptionsBackend,
    conversationId: String?,
    currentModel: AiModel,
    selectedModelId: String,
    showQuota: Boolean,
): ComposerCardSections {
    LaunchedEffect(backend, conversationId, selectedModelId, showQuota) {
        if (showQuota) viewModel.refreshNativeComposerQuota(backend, conversationId, selectedModelId)
    }
    return key(backend, conversationId) {
    val context = LocalContext.current
    val modelIdFlow = remember { MutableStateFlow(selectedModelId) }
    androidx.compose.runtime.SideEffect {
        if (modelIdFlow.value != selectedModelId) modelIdFlow.value = selectedModelId
    }
    val optionsFlow = remember {
        modelIdFlow.flatMapLatest { id -> backend.observeChatOptions(id) }
    }
    val options by optionsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val windows = if (showQuota) {
        val quotaFlow = remember(viewModel, backend, currentModel) { viewModel.observeNativeComposerQuota(backend, currentModel) }
        quotaFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
    } else emptyList()
    val pending by viewModel.confirmedComposerChoices.collectAsStateWithLifecycle()
    val binding = viewModel.nativeComposerBinding(backend, conversationId, selectedModelId)
    androidx.compose.runtime.DisposableEffect(binding) {
        if (binding != null) viewModel.attachConfirmedComposer(binding)
        onDispose { if (binding != null) viewModel.detachConfirmedComposer(binding) }
    }
    LaunchedEffect(binding, options, pending) {
        if (binding != null) viewModel.observeConfirmedComposerChoices(binding, options)
    }
    // A native settings refresh can temporarily omit a confirmed control. Preserve its
    // measured row only while the same native owner still has a pending selection.
    val lastOptions = remember(binding) { linkedMapOf<String, ai.antigem.data.agent.AgentControl>() }
    androidx.compose.runtime.SideEffect {
        options.forEach { lastOptions[it.id] = it }
    }
    val liveOptions = options.associateBy { it.id }
    val waiting = lastOptions.values.filter { option ->
        option.id !in liveOptions && binding != null &&
            pending.containsKey(ChatViewModel.NativeComposerKey(binding, option.id))
    }
    val displayOptions = if (waiting.isEmpty()) options else {
        val retained = waiting.associateBy { it.id }
        lastOptions.keys.mapNotNull { liveOptions[it] ?: retained[it] } +
            options.filter { it.id !in lastOptions }
    }
    val controlGroups = remember(displayOptions, pending, binding, context, viewModel, backend, conversationId, selectedModelId) {
        displayOptions.filter { it.isChatControl }.map { option ->
            val requested = binding?.let { pending[ChatViewModel.NativeComposerKey(it, option.id)] }
            option.toComposerGroup(context, pending = requested) { id, choice ->
                if (option.confirmedWrite) {
                    if (binding != null) viewModel.selectConfirmedComposerChoice(binding, option, choice)
                } else if (viewModel.isFocusedNativeOptionsBackend(backend, conversationId)) {
                    backend.selectChatOption(conversationId, selectedModelId, id, choice)
                }
            }
        }
    }
    ComposerCardSections(quotaWindows = windows, controlGroups = controlGroups)
}
}

@Composable
private fun ExecutionGoalCapsule(
    goal: ai.antigem.data.agent.codex.CodexChatBackend.NativeGoal?,
    expanded: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val statusTone = when (goal?.status) {
        "complete" -> ai.antigem.ui.designsystem.DsStatusTone.SUCCESS
        "blocked", "usageLimited", "budgetLimited" -> ai.antigem.ui.designsystem.DsStatusTone.WARNING
        else -> ai.antigem.ui.designsystem.DsStatusTone.NEUTRAL
    }
    val dotColor = when {
        goal == null -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        goal.status == "active" -> MaterialTheme.colorScheme.primary
        else -> ai.antigem.ui.designsystem.dsStatusContentColor(statusTone)
    }
    val pulseAlpha = ai.antigem.theme.AppMotion.statusPulseAlpha(active = goal?.status == "active")
    val summary = remember(goal?.objective, goal?.status) {
        val line = goal?.objective?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        when {
            goal == null -> "执行目标"
            line.isNotEmpty() -> line
            goal.status == "active" -> "目标进行中"
            goal.status == "paused" -> "目标已暂停"
            goal.status == "blocked" -> "目标受阻"
            goal.status == "usageLimited" -> "额度受限"
            goal.status == "budgetLimited" -> "预算受限"
            goal.status == "complete" -> "目标已完成"
            else -> "执行目标"
        }
    }
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.pill),
        color = ai.antigem.ui.designsystem.dsMaterialCardColor(
            if (expanded) MaterialTheme.colorScheme.surfaceContainerHigh
            else MaterialTheme.colorScheme.surfaceVariant
        ),
        border = BorderStroke(
            AntiGemDesign.borders.hairline,
            if (expanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        ),
        modifier = modifier
            .widthIn(max = 172.dp)
            .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .padding(horizontal = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        dotColor.copy(alpha = pulseAlpha?.value ?: dotColor.alpha),
                        androidx.compose.foundation.shape.CircleShape
                    )
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.labelMedium,
                color = if (goal == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ExecutionPlanCapsule(
    plan: ai.antigem.domain.model.StructuredBlock.PlanProgress,
    expanded: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val total = plan.steps.size
    val completed = plan.completedCount
    val hasRunningStep = plan.steps.any { it.executionState.isActive }
    val active = hasRunningStep || (plan.status.isActive && (total == 0 || completed < total))
    val allDone = (total > 0 && completed == total) || (!active && plan.status == ai.antigem.domain.model.ExecutionState.SUCCESS)
    val failed = plan.status == ai.antigem.domain.model.ExecutionState.FAILED ||
        plan.steps.any { it.executionState == ai.antigem.domain.model.ExecutionState.FAILED }
    val statusTone = when {
        failed -> ai.antigem.ui.designsystem.DsStatusTone.WARNING
        allDone -> ai.antigem.ui.designsystem.DsStatusTone.SUCCESS
        else -> ai.antigem.ui.designsystem.DsStatusTone.NEUTRAL
    }
    val dotColor = if (active) MaterialTheme.colorScheme.primary
        else ai.antigem.ui.designsystem.dsStatusContentColor(statusTone)
    val pulseAlpha = ai.antigem.theme.AppMotion.statusPulseAlpha(active = active)
    val summary = remember(plan.title, completed, total) {
        if (total > 0) "计划 $completed/$total"
        else plan.title.ifBlank { "执行计划" }
    }
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.pill),
        color = ai.antigem.ui.designsystem.dsMaterialCardColor(
            if (expanded) MaterialTheme.colorScheme.surfaceContainerHigh
            else MaterialTheme.colorScheme.surfaceVariant
        ),
        border = BorderStroke(
            AntiGemDesign.borders.hairline,
            if (expanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        ),
        modifier = modifier
            .widthIn(max = 172.dp)
            .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .padding(horizontal = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        dotColor.copy(alpha = pulseAlpha?.value ?: dotColor.alpha),
                        androidx.compose.foundation.shape.CircleShape
                    )
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
