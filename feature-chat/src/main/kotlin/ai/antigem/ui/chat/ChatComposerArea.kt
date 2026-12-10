@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.components.planRunStatusLabel
import androidx.compose.ui.res.pluralStringResource
import ai.antigem.ui.components.displayExecutionPlanTitle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.ui.designsystem.DsButtonAnchoredPopup
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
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
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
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
import androidx.compose.ui.graphics.Color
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
    val isDshChat: Boolean = false,
    val dshConnected: Boolean = false,
    val dshRuntimeStatus: ai.antigem.data.local.DshLocalRuntime.Status = ai.antigem.data.local.DshLocalRuntime.Status(),
    val dshAccountState: ai.antigem.data.agent.dsh.DshAccountManager.State = ai.antigem.data.agent.dsh.DshAccountManager.State(),
    val dshPendingApprovals: List<ai.antigem.protocol.dsh.DshApprovalRequest> = emptyList(),
    val dshPendingQuestions: List<ai.antigem.protocol.dsh.DshUserQuestionRequest> = emptyList(),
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
    val onOpenAcpSettings: () -> Unit = {},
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
    composerWidthPx: Int,
    onComposerWidthChanged: (Int) -> Unit,
    onAttachmentAnchorChanged: (IntRect) -> Unit,
    onTurnStatusChanged: (AgentRunSnapshot?) -> Unit,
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
    var quickModelOpen by remember { mutableStateOf(false) }
    val quickDrag = remember { QuickModelDragState() }
    val workspaceTransition = remember { androidx.compose.animation.core.MutableTransitionState(false) }
    workspaceTransition.targetState = workspaceExpanded
    LaunchedEffect(state.activeConversationKey, state.isModelPopoverOpen, state.isAttachmentMenuOpen, state.isReadOnlyChat, state.isActivelyRunning) {
        workspaceExpanded = false
    }
    LaunchedEffect(state.activeConversationKey) {
        quickModelOpen = false
        quickDrag.clear()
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
    fun finishQuickModel(picked: QuickModelEntry?) {
        if (!quickModelOpen) return
        quickModelOpen = false
        quickDrag.clear()
        if (picked == null) return
        if (picked.isMore) {
            callbacks.onOpenModelSelector()
        } else {
            val currentId = activeControls?.modelId?.takeIf { currentConv?.acpProvider != null }
                ?: state.selectedModelId
            if (picked.id != currentId) viewModel.selectModelForConversation(currentConv?.id, picked.id)
        }
    }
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
                if ((isClaudeChat || isOpenCodeChat || state.isDshChat) && chatSubagents.isNotEmpty()) {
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
                        val isCustomAcp = currentConv?.acpProvider?.let {
                            it.isNotBlank() && it !in setOf("agy", "codex", "claude", "opencode")
                        } == true
                        AgentConnectionStrip(
                            agent = currentConv?.agent ?: state.draftAgent,
                            connection = controls.connection,
                            connectionError = acpError,
                            onConnect = viewModel::reconnectChatControls,
                            acpProviderName = currentConv?.acpProviderName?.takeIf { isCustomAcp },
                            onOpenAcpSettings = if (currentConv?.acpProvider != null) callbacks.onOpenAcpSettings else null,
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
                remember(context) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context) }
                val showBottomWorkspace = state.navStyle.usesBottomWorkspace && !isReadOnlyChat
                val workspaceLayout by ai.antigem.data.preferences.ChatNavStylePrefs.workspaceLayout.collectAsState()
                val showLocalRuntime = showBottomWorkspace && !isPaseoChat && currentConv?.isCloud != true &&
                    !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
                var workspaceRuntimeId by remember(currentConv?.id, showLocalRuntime) { mutableStateOf<String?>(null) }
                LaunchedEffect(showLocalRuntime, currentConv?.id, currentConv?.agent, currentConv?.acpProvider,
                    acpComposer?.third?.first, state.codexState, state.openCodeState, state.claudeState,
                    state.dshRuntimeStatus, systemConnectionState, workspaceExpanded) {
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
                val separateWorkspace = showBottomWorkspace &&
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
                SideEffect { onTurnStatusChanged(visibleRunSnapshot) }

                val workspaceLabel = stringResource(R.string.project_sidebar_select_project)
                val cloudLabel = stringResource(R.string.main_ui_cloud)
                val bottomWorkspaceName = when {
                    currentConv?.isCloud == true -> ai.antigem.data.agent.agy.AgyCloud.projectName(currentConv.cloudProjectId) ?: cloudLabel
                    else -> currentConv?.workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { File(it).name } ?: workspaceLabel
                }
                val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                val panelHeight = (configuration.screenHeightDp.dp * 0.55f).coerceAtMost(420.dp)
                val panelWidth = (configuration.screenWidthDp.dp - 24.dp).coerceIn(1.dp, 400.dp)

                val availability = resolveComposerAvailability(state, activeControls, hasBackendControls)

                // DSH account quota / session-expired / sign-in-required inline alert banner.
                val dshAccountAlert by viewModel.dshBackend.accountAlert.collectAsStateWithLifecycle()
                val dshAccountState by viewModel.dshBackend.accountState.collectAsStateWithLifecycle()
                DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && dshAccountAlert != null) {
                    dshAccountAlert?.let { alert ->
                        ai.antigem.ui.dsh.DshAccountAlertBanner(
                            alert = alert,
                            topUpUrl = dshAccountState.links?.topUpUrl,
                            onSignIn = { viewModel.dshBackend.startOfficialSignIn(autoInstallIfMissing = false) },
                            onDismiss = { viewModel.dshBackend.dismissAccountAlert() }
                        )
                    }
                }

                // Shared Plan Mode status pill with one-tap exit across DSH, Codex, and Claude.
                val dshActionCards by viewModel.dshBackend.actionCards.collectAsStateWithLifecycle()
                DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && dshActionCards.isNotEmpty()) {
                    ai.antigem.ui.dsh.DshActionCardsPanel(
                        cards = dshActionCards,
                        onAct = { cardId, verb -> viewModel.dshBackend.actOnActionCard(cardId, verb) }
                    )
                }

                val dshGoal by viewModel.dshBackend.goalState.collectAsStateWithLifecycle()
                val dshTeam by viewModel.dshBackend.agentTeamState.collectAsStateWithLifecycle()
                val dshJobs by viewModel.dshBackend.backgroundJobs.collectAsStateWithLifecycle()
                val dshTrajectory by viewModel.dshBackend.trajectory.collectAsStateWithLifecycle()
                DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat && dshGoal?.isVisible == true) {
                    dshGoal?.let { g ->
                        ai.antigem.ui.dsh.DshGoalBar(
                            goal = g,
                            onEdit = { viewModel.dshBackend.editGoal(it) },
                            onPause = { viewModel.dshBackend.pauseGoal() },
                            onResume = { viewModel.dshBackend.resumeGoal() },
                            onClear = { viewModel.dshBackend.clearGoal() }
                        )
                    }
                }
                DsExpandableContent(expanded = state.isDshChat && !isReadOnlyChat) {
                    ai.antigem.ui.dsh.DshSessionToolsStrip(
                        backend = viewModel.dshBackend,
                        jobs = dshJobs,
                        teamState = dshTeam,
                        trajectory = dshTrajectory,
                        onInsertMention = { mention ->
                            inputState.edit {
                                val prefix = if (length > 0 && !asCharSequence().endsWith(" ")) " " else ""
                                append("$prefix$mention ")
                            }
                        }
                    )
                }

                val dshPlanActive by viewModel.dshBackend.planModeActive.collectAsStateWithLifecycle()
                val codexPlanActive by viewModel.codexBackend.planMode.collectAsStateWithLifecycle()
                val claudePermMode by viewModel.claudeBackend.permissionMode.collectAsStateWithLifecycle()
                val isPlanModeActive = !isReadOnlyChat && when {
                    state.isDshChat -> dshPlanActive
                    state.isCodexChat -> codexPlanActive == true
                    state.isClaudeChat -> claudePermMode.equals("plan", ignoreCase = true)
                    else -> false
                }
                DsExpandableContent(expanded = isPlanModeActive) {
                    PlanModeStatusBar(
                        onExit = {
                            when {
                                state.isDshChat -> viewModel.dshBackend.exitPlanMode()
                                state.isCodexChat -> viewModel.codexBackend.setPlanMode(false)
                                state.isClaudeChat -> viewModel.claudeBackend.setPermissionMode("default")
                            }
                        }
                    )
                }

                // Chat Input Bar with Bottom Model & Thinking Selector Pills (Claude Android Style)
                if (!isReadOnlyChat) ChatInputBar(
                    onComposerWidthChanged = onComposerWidthChanged,
                    onAttachmentAnchorChanged = onAttachmentAnchorChanged,
                    onModelAnchorChanged = { modelAnchor = it },
                    onQuickModelDragStart = if (!state.isPaseoChat && !state.isReadOnlyChat) {
                        {
                            callbacks.onSetModelPopoverOpen(false)
                            workspaceExpanded = false
                            quickDrag.clear()
                            quickModelOpen = true
                        }
                    } else null,
                    onQuickModelDragMove = { pos -> if (quickModelOpen) quickDrag.move(pos) },
                    onQuickModelDragEnd = { committed ->
                        finishQuickModel(if (committed) quickDrag.pick() else null)
                    },
                    isAttachmentMenuOpen = state.isAttachmentMenuOpen,
                    contextState = if (state.showContextUsage) state.activeContextState else null,
                    contextAtTop = state.contextAtComposerTop,
                    onOpenContextDetails = { callbacks.onOpenChatTelemetry() },
                    isOnline = availability.isOnline,
                    isAuth = availability.isAuth,
                    offlineMessage = availability.offlineMessage(context),
                    selectedModel = state.currentModel,
                    quota = if (state.showModelQuota) state.currentQuota else null,
                    showModelSelector = true,
                    separateWorkspace = separateWorkspace,
                    workspaceStatus = if (state.currentConv != null) {
                        val convId = state.currentConv.id
                        val latestPlan = remember(state.messages) { activeSessionPlan(state.messages) }
                        val activeSnapshot = visibleRunSnapshot ?: state.activeRunState.takeIf { it.conversationId == convId }
                        if (latestPlan != null) {
                            {
                                var processAnchor by remember { mutableStateOf<IntRect?>(null) }
                                var processExpanded by remember(convId) { mutableStateOf(false) }
                                val processTransition = remember { androidx.compose.animation.core.MutableTransitionState(false) }
                                LaunchedEffect(processExpanded) { processTransition.targetState = processExpanded }
                                BackHandler(enabled = processExpanded) { processExpanded = false }
                                Box {
                                    ExecutionPlanCapsule(
                                        plan = latestPlan,
                                        expanded = processExpanded,
                                        modifier = Modifier.dsReportButtonAnchor { processAnchor = it },
                                        onClick = {
                                            focusManager.clearFocus(force = true)
                                            keyboardController?.hide()
                                            processExpanded = !processExpanded
                                        }
                                    )
                                    val anchor = processAnchor
                                    if (anchor != null && (processExpanded || processTransition.currentState || !processTransition.isIdle)) {
                                        DsButtonAnchoredPopup(
                                            anchor = anchor,
                                            onDismissRequest = { processExpanded = false },
                                            horizontalAlignment = Alignment.End
                                        ) {
                                            DsAnchoredPopupMotion(
                                                visibleState = processTransition,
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
                                                    Column(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .verticalScroll(rememberScrollState()),
                                                        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                                                    ) {
                                                        ai.antigem.ui.components.PlanProgressCard(
                                                            block = latestPlan,
                                                            initiallyExpanded = true,
                                                            showStatusCounts = true
                                                        )
                                                        ai.antigem.ui.designsystem.DsHairlineDivider()
                                                        ExecutionPlanAgentStatus(
                                                            viewModel = viewModel,
                                                            conversation = state.currentConv,
                                                            messages = state.messages,
                                                            snapshot = activeSnapshot,
                                                            nativeConversations = chatSubagents
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else null
                    } else null,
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
                                    durationMs = if (capsulePressed) 60 else 140,
                                    reducedMotion = reducedMotion
                                ),
                                label = "workspace_capsule_highlight"
                            )
                            Box {
                                val wsBase = if (workspaceExpanded) MaterialTheme.colorScheme.surfaceContainerHigh
                                    else MaterialTheme.colorScheme.surfaceVariant
                                val wsShape = RoundedCornerShape(AntiGemDesign.radii.pill)
                                val wsGlass = dsMaterialHasBackdrop()
                                Surface(
                                    modifier = Modifier
                                        .dsReportButtonAnchor { workspaceAnchor = it }
                                        .graphicsLayer {
                                            scaleX = capsuleScale
                                            scaleY = capsuleScale
                                        }
                                        .then(if (wsGlass) Modifier.dsMaterialBackdrop(wsShape, wsBase) else Modifier),
                                    shape = wsShape,
                                    color = if (wsGlass) Color.Transparent else ai.antigem.ui.designsystem.dsMaterialCardColor(wsBase),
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
                                                            style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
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
                    composerActions = null,
                    textFieldState = inputState,
                    onOpenModelSelector = { callbacks.onSetModelPopoverOpen(true) },
                    isStreaming = isActivelyRunning,
                    isBackgroundActive = isBackgroundActive,
                    onSendMessage = { text ->
                        if (hasBackendControls && isActivelyRunning && (activeControls?.canSteer != true || attachments.isNotEmpty())) {
                            ai.antigem.ui.components.AppToastHelper.showToast(
                                if (attachments.isNotEmpty()) "当前回答生成中，暂不支持追加附件，请等待完成或先停止"
                                else "当前回答生成中，请等待完成或先停止后再发送",
                                ai.antigem.ui.components.ChatToastType.INFO
                            )
                            return@ChatInputBar
                        }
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

    val quickAnchor = modelAnchor
    if (quickModelOpen && quickAnchor != null && composerWidthPx > 0 && !state.isPaseoChat) {
        val claudeInfos = if (state.isClaudeChat) claudeBackend.modelInfos.collectAsStateWithLifecycle().value else emptyList()
        val activeQuickModelId = activeControls?.modelId?.takeIf { currentConv?.acpProvider != null }
            ?: state.selectedModelId
        val allModelsLabel = stringResource(R.string.chat_quick_model_all_models)
        val quickEntries = remember(
            allModelsLabel,
            currentConv?.acpProvider,
            activeControls?.models,
            state.isClaudeChat,
            claudeInfos,
            state.enabledModels,
            activeQuickModelId
        ) {
            val raw: List<QuickModelEntry> = when {
                currentConv?.acpProvider != null -> activeControls?.models.orEmpty().map { m ->
                    QuickModelEntry(
                        id = m.id,
                        name = m.displayName.ifBlank { m.id },
                        family = m.family
                    )
                }
                state.isClaudeChat && claudeInfos.isNotEmpty() -> claudeInfos.filterNot { it.disabled }.map { m ->
                    QuickModelEntry(
                        id = m.value,
                        name = m.displayName.ifBlank { m.value },
                        family = ai.antigem.domain.model.ModelFamily.CLAUDE
                    )
                }
                else -> state.enabledModels.map { m ->
                    QuickModelEntry(
                        id = m.id,
                        name = m.displayName.ifBlank { m.id },
                        family = m.family
                    )
                }
            }
            val capped = if (raw.size <= 6) raw else {
                val top = raw.take(6).toMutableList()
                val cur = raw.firstOrNull { it.id == activeQuickModelId }
                if (cur != null && top.none { it.id == cur.id }) {
                    top[top.lastIndex] = cur
                }
                top
            }
            buildList {
                add(QuickModelEntry(id = "__more__", name = allModelsLabel, isMore = true))
                addAll(capped)
            }
        }
        ComposerQuickModelPopover(
            entries = quickEntries,
            currentModelId = activeQuickModelId,
            composerWidth = with(LocalDensity.current) { composerWidthPx.toDp() },
            anchor = quickAnchor,
            drag = quickDrag,
            onSelect = { finishQuickModel(it) },
            onDismiss = { finishQuickModel(null) }
        )
    }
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
    fun showToast(message: String, type: ChatToastType? = null) = callbacks.showToast(message, type)
    val modelControlsReady = resolveComposerAvailability(state, activeControls, hasBackendControls).controlsReady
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
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    val fallbackTeamAgent = enabledAgents.firstOrNull { ai.antigem.data.agent.paseo.teamProviderId(it) != null }
    val isAgyNonCloud = primaryAgent == AgentKind.AGY && currentConv?.isCloud != true
    val executionModes = buildList {
        if (isAgyNonCloud && !isPaseoChat) {
            add(ComposerControlOption("agy-hub", "Hub", !isAgyAcp) {
                if (canSwitchOwner() && isAgyAcp) {
                    if (viewModel.switchAgyProtocol(currentConv?.id, useAcp = false)) {
                        callbacks.onSetModelPopoverOpen(false)
                    }
                }
            })
            if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                add(ComposerControlOption("agy-acp", "ACP", isAgyAcp) {
                    if (canSwitchOwner() && !isAgyAcp) {
                        if (viewModel.switchAgyProtocol(currentConv?.id, useAcp = true)) {
                            callbacks.onSetModelPopoverOpen(false)
                        }
                    }
                })
            }
            if (fallbackTeamAgent != null) {
                add(ComposerControlOption("paseo-team", if (switchingTeam) "Team…" else "Team", false) {
                    if (canSwitchOwner()) {
                        switchingTeam = true
                        teamSwitchScope.launch {
                            try {
                                if (viewModel.enterTeamMode(currentConv?.id, fallbackTeamAgent, "")) {
                                    callbacks.onSetModelPopoverOpen(false)
                                }
                            } finally {
                                switchingTeam = false
                            }
                        }
                    }
                })
            }
        } else {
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
    }

    // Keep selectedModelId out of the popover key so switching reasoning tiers
    // (including AGY Hub model-variant tiers) preserves DsSlidingSelector spring
    // animations instead of tearing down and recreating the popup on every slide.
    val unifiedControlGroups = buildList {
        addAll(sections.controlGroups)
        if (isPaseoChat && state.isActivelyRunning) {
            add(
                ComposerOptionGroup(
                    category = ai.antigem.data.agent.AgentControlCategory.OTHER,
                    title = stringResource(R.string.agclio_composer_send_while_running),
                    advanced = false,
                    id = "paseo-turn-behavior",
                    options = listOf(
                        ComposerControlOption(
                            id = "steer",
                            label = stringResource(R.string.paseo_composer_steer),
                            selected = state.paseoTurnBehavior == "steer",
                            onSelect = { callbacks.onSetPaseoTurnBehavior("steer") }
                        ),
                        ComposerControlOption(
                            id = "interrupt",
                            label = stringResource(R.string.paseo_composer_interrupt),
                            selected = state.paseoTurnBehavior == "interrupt",
                            onSelect = { callbacks.onSetPaseoTurnBehavior("interrupt") }
                        )
                    )
                )
            )
        }
    }
    androidx.compose.runtime.key(state.activeConversationKey, source, nativeOptionsBackend) {
    ComposerModelCardPopover(
        currentModel = currentModel,
        composerWidth = with(LocalDensity.current) { composerWidthPx.toDp() },
        anchor = activeModelAnchor,
        quotaWindows = sections.quotaWindows.takeIf { state.showModelQuota }.orEmpty(),
        quotaSections = sections.quotaSections.takeIf { state.showModelQuota }.orEmpty(),
        accountBalance = sections.accountBalance.takeIf { state.showModelQuota },
        quotaLoading = state.showModelQuota && source == ComposerControlSource.ROUTED && chatControlQuota?.loading == true,
        quotaError = chatControlQuota?.error.takeIf { state.showModelQuota && source == ComposerControlSource.ROUTED },
        executionModes = executionModes.takeIf { it.size > 1 }.orEmpty(),
        controlGroups = unifiedControlGroups,
        extraActions = emptyList(),
        onOpenFullPicker = { callbacks.onOpenModelSelector() },
        onDismiss = { callbacks.onSetModelPopoverOpen(false) },
    )
    }
}

/** One immutable presentation of the existing model card; native state remains in its backend. */
private data class ComposerCardSections(
    val quotaWindows: List<ai.antigem.domain.model.QuotaWindowUi> = emptyList(),
    val quotaSections: List<Pair<String, List<ai.antigem.domain.model.QuotaWindowUi>>> = emptyList(),
    val accountBalance: ComposerBalanceUi? = null,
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
        projectComposerControlGroups(context, controls.options) { option, choice ->
            viewModel.selectChatOption(option.id, choice, controls.conversationId)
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
    val accountBalance = if (showQuota) {
        val balanceFlow = remember(viewModel, backend) { viewModel.observeNativeComposerBalance(backend) }
        balanceFlow.collectAsStateWithLifecycle(initialValue = null).value
    } else null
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
        projectComposerControlGroups(
            context = context,
            controls = displayOptions,
            pendingOf = { option -> binding?.let { pending[ChatViewModel.NativeComposerKey(it, option.id)] } },
        ) { option, choice ->
            if (option.confirmedWrite) {
                if (binding != null) viewModel.selectConfirmedComposerChoice(binding, option, choice)
            } else if (viewModel.isFocusedNativeOptionsBackend(backend, conversationId)) {
                backend.selectChatOption(conversationId, selectedModelId, option.id, choice)
            }
        }
    }
    ComposerCardSections(quotaWindows = windows, accountBalance = accountBalance, controlGroups = controlGroups)
}
}

/** Read-only projection inside the existing plan popup; no extra agent state store. */
@Composable
private fun ExecutionPlanAgentStatus(
    viewModel: ChatViewModel,
    conversation: Conversation,
    messages: List<ChatMessage>,
    snapshot: AgentRunSnapshot?,
    nativeConversations: List<Conversation>
) {
    val acpChildren = if (conversation.acpProvider != null) key(conversation.id) {
        val flow = remember(viewModel, conversation.id) {
            viewModel.activeAcp.map { session ->
                session?.takeIf { it.transcript.conversation.id == conversation.id }?.nativeChildren.orEmpty()
            }.distinctUntilChanged()
        }
        flow.collectAsStateWithLifecycle(initialValue = emptyList()).value
    } else emptyList()
    val children = remember(messages, acpChildren, nativeConversations) {
        val live = acpChildren.map { it.toActivity() } + nativeConversations.map { child ->
            StructuredBlock.SubagentActivity(
                id = child.id, childConversationId = child.id,
                status = when {
                    child.runPhase == AgentRunPhase.WAITING_APPROVAL -> ExecutionState.WAITING_APPROVAL
                    child.runPhase == AgentRunPhase.WAITING_INPUT -> ExecutionState.WAITING_INPUT
                    child.runPhase == AgentRunPhase.COMPLETED -> ExecutionState.SUCCESS
                    child.runPhase == AgentRunPhase.FAILED -> ExecutionState.FAILED
                    child.runPhase == AgentRunPhase.CANCELED -> ExecutionState.CANCELED
                    child.runPhase == AgentRunPhase.INTERRUPTED -> ExecutionState.TERMINATED
                    child.runPhase.isActive || child.isRunning -> ExecutionState.RUNNING
                    else -> ExecutionState.UNKNOWN
                },
                role = child.subagentRole.orEmpty().ifBlank { child.title },
                agentType = child.subagentTypeName.orEmpty(),
                resultSummary = child.runSummary.orEmpty()
            )
        }
        planSubagents(messages, live)
    }
    val agentName = conversation.acpProviderName?.takeIf(String::isNotBlank)
        ?: if (conversation.paseo) "Paseo" else when (conversation.agent) {
            AgentKind.AGY -> "AGY"
            AgentKind.CODEX -> "Codex"
            AgentKind.OPENCODE -> "OpenCode"
            AgentKind.CLAUDE -> "Claude Code"
            AgentKind.DSH -> "DSH"
        }
    val phase = snapshot?.phase
    val mainState = when (phase) {
        AgentRunPhase.WAITING_APPROVAL -> ExecutionState.WAITING_APPROVAL
        AgentRunPhase.WAITING_INPUT -> ExecutionState.WAITING_INPUT
        AgentRunPhase.COMPLETED -> ExecutionState.SUCCESS
        AgentRunPhase.FAILED -> ExecutionState.FAILED
        AgentRunPhase.CANCELED -> ExecutionState.CANCELED
        AgentRunPhase.INTERRUPTED -> ExecutionState.TERMINATED
        AgentRunPhase.QUEUED, AgentRunPhase.WAITING_MODEL -> ExecutionState.QUEUED
        null, AgentRunPhase.IDLE -> ExecutionState.UNKNOWN
        else -> ExecutionState.RUNNING
    }
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.agclio_execution_plan_agent_status), style = AntiGemDesign.typography.sectionTitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            snapshot?.takeIf { it.activeSubagentCountKnown == true && it.activeSubagentCount > 0 }?.activeSubagentCount?.let {
                Text(pluralStringResource(R.plurals.agclio_execution_plan_active_agents, it, it), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        ai.antigem.ui.components.PlanAgentStatusRow(
            title = stringResource(R.string.agclio_execution_plan_main_agent, agentName),
            detail = snapshot?.targetObject.orEmpty(),
            status = mainState,
            statusLabel = planRunStatusLabel(snapshot),
            mainAgent = true
        )
        children.forEach { child ->
            ai.antigem.ui.components.PlanAgentStatusRow(
                title = child.role.ifBlank { child.agentType }.ifBlank { stringResource(R.string.agclio_execution_plan_subagent) },
                detail = child.taskPrompt.ifBlank { child.resultSummary },
                status = child.status
            )
        }
    }
}

@Composable
private fun ExecutionPlanCapsule(
    plan: StructuredBlock.PlanProgress,
    expanded: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val total = plan.steps.size
    val completed = plan.completedCount
    val stopped = plan.status in setOf(
        ExecutionState.FAILED,
        ExecutionState.REJECTED,
        ExecutionState.TERMINATED,
        ExecutionState.CANCELED
    )
    val runningStep = plan.steps.firstOrNull { it.executionState == ExecutionState.RUNNING }
        ?.takeUnless { stopped }
    val active = !stopped && (runningStep != null || (plan.status.isActive && (total == 0 || completed < total)))
    val allDone = (total > 0 && completed == total) || (total == 0 && plan.status == ExecutionState.SUCCESS)
    val failed = plan.status == ExecutionState.FAILED ||
        plan.steps.any { it.executionState == ExecutionState.FAILED }
    val statusTone = when {
        failed -> ai.antigem.ui.designsystem.DsStatusTone.WARNING
        allDone -> ai.antigem.ui.designsystem.DsStatusTone.SUCCESS
        else -> ai.antigem.ui.designsystem.DsStatusTone.NEUTRAL
    }
    val activeStepText = runningStep?.text?.trim().orEmpty()
    val summary = when {
        total > 0 && activeStepText.isNotEmpty() -> "$completed/$total · $activeStepText"
        total > 0 -> stringResource(R.string.agclio_execution_plan_progress, completed, total)
        else -> displayExecutionPlanTitle(plan.title)
    }
    val dotColor = if (active) MaterialTheme.colorScheme.primary
        else ai.antigem.ui.designsystem.dsStatusContentColor(statusTone)
    val pulseAlpha = ai.antigem.theme.AppMotion.statusPulseAlpha(active = active)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val reducedMotion = AntiGemDesign.reducedMotion
    val capsuleScale by animateFloatAsState(
        targetValue = if (pressed && !reducedMotion) 0.98f else 1f,
        animationSpec = if (reducedMotion) snap() else AppMotion.Springs.pressFeedback(),
        label = "plan_capsule_scale"
    )
    val capsuleOverlayAlpha by animateFloatAsState(
        targetValue = if (pressed) 0.055f else 0f,
        animationSpec = AppMotion.standardTween(
            durationMs = if (pressed) 60 else 140,
            reducedMotion = reducedMotion
        ),
        label = "plan_capsule_highlight"
    )
    val pillShape = RoundedCornerShape(AntiGemDesign.radii.pill)
    val pillBase = if (expanded) MaterialTheme.colorScheme.surfaceContainerHigh
        else MaterialTheme.colorScheme.surfaceVariant
    val pillGlass = dsMaterialHasBackdrop()
    Surface(
        shape = pillShape,
        color = if (pillGlass) Color.Transparent else ai.antigem.ui.designsystem.dsMaterialCardColor(pillBase),
        border = BorderStroke(
            AntiGemDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        ),
        modifier = modifier
            .widthIn(max = 204.dp)
            .graphicsLayer {
                scaleX = capsuleScale
                scaleY = capsuleScale
            }
            .then(if (pillGlass) Modifier.dsMaterialBackdrop(pillShape, pillBase) else Modifier)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = capsuleOverlayAlpha))
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick
                )
                .graphicsLayer { alpha = if (pressed) 0.68f else 1f }
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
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
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Icon(
                imageVector = if (expanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PlanModeStatusBar(
    onExit: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.pill),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
            border = BorderStroke(
                AntiGemDesign.borders.hairline,
                MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
            )
        ) {
            Row(
                modifier = Modifier
                    .clickable(onClick = onExit)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Plan,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "计划模式",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Text(
                    text = "· 退出",
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f)
                )
                Icon(
                    imageVector = DsRoundedIcons.Close,
                    contentDescription = "退出计划模式",
                    tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}
