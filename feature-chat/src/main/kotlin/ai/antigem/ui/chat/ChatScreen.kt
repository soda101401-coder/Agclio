package ai.antigem.ui.chat

import ai.antigem.data.preferences.ChatDisplayPrefs
import ai.antigem.ui.components.LocalChatVisualStyle
import ai.antigem.ui.components.LocalChatDisplayMode
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.rememberDsAmbientGlow
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.dsTopEdgeMaterial
import androidx.compose.ui.layout.onSizeChanged
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.*
import ai.antigem.ui.components.LocalFileLinkHandler
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(),
    onNavigateToIde: () -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToFiles: (() -> Unit)? = null,
    isVisible: Boolean = true,
    isTopBarVisible: Boolean = isVisible
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val newChatAgent by viewModel.newChatAgent.collectAsStateWithLifecycle()
    val backendControls by viewModel.activeControls.collectAsStateWithLifecycle()
    val canonicalMessages by viewModel.messages.collectAsStateWithLifecycle()
    val artifacts by viewModel.artifacts.collectAsStateWithLifecycle()
    val attachments by viewModel.attachments.collectAsStateWithLifecycle()
    val providerSelectedModelId by viewModel.selectedModelId.collectAsStateWithLifecycle()
    val availableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val enabledModels by viewModel.enabledModels.collectAsStateWithLifecycle()
    val isRefreshingModels by viewModel.isRefreshingModels.collectAsStateWithLifecycle()
    val quotas by viewModel.quotas.collectAsStateWithLifecycle()
    val conversationError by viewModel.conversationError.collectAsStateWithLifecycle()
    val isActivelyRunning by viewModel.isCurrentChatActivelyRunning.collectAsStateWithLifecycle()
    val isBackgroundActive by viewModel.isCurrentChatBackgroundActive.collectAsStateWithLifecycle()
    val isLocalToolsInstalled by viewModel.isLocalToolsInstalled.collectAsStateWithLifecycle(initialValue = false)
    val agyHubUrl by viewModel.agyHubUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val showModelQuota by viewModel.authPreferences.showModelQuota.collectAsStateWithLifecycle(initialValue = true)
    val showContextUsage by viewModel.authPreferences.showContextUsage.collectAsStateWithLifecycle(initialValue = true)
    val hasSeenTerminalLauncherOnboarding by viewModel.authPreferences.hasSeenTerminalLauncherOnboarding.collectAsStateWithLifecycle(initialValue = true)
    val defaultFoldMinimum by viewModel.authPreferences.completedToolFoldMinimum.collectAsStateWithLifecycle(initialValue = 0)
    remember(context) { ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context) }
    val contextNavStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsStateWithLifecycle()
    val contextPosition by ai.antigem.data.preferences.ChatNavStylePrefs.contextPosition.collectAsStateWithLifecycle()
    val capsuleLongPress by ai.antigem.data.preferences.ChatNavStylePrefs.longPressAction.collectAsStateWithLifecycle()
    val systemConnectionState by viewModel.systemConnectionState.collectAsStateWithLifecycle()
    val activeRunState by viewModel.activeRunState.collectAsStateWithLifecycle()
    val activeContextState by viewModel.activeContextState.collectAsStateWithLifecycle()
    val activeSessionUsage by viewModel.activeSessionUsage.collectAsStateWithLifecycle()
    val activeReportedUsage by viewModel.activeReportedUsage.collectAsStateWithLifecycle()
    val chatDisplayPolicy by viewModel.chatDisplayPolicy.collectAsStateWithLifecycle()
    val messageCheckpoints by viewModel.messageCheckpoints.collectAsStateWithLifecycle()
    val cloudProjects by ai.antigem.data.agent.agy.AgyCloud.projects.collectAsStateWithLifecycle()
    val cloudEnabled by ai.antigem.data.agent.agy.AgyCloud.enabled.collectAsStateWithLifecycle()
    val usedProjects by IdeDaemonManager.projects.collectAsStateWithLifecycle()
    val paseoWorkspaces by viewModel.paseoBackend.workspaces.collectAsStateWithLifecycle()
    val paseoProviders by viewModel.paseoBackend.providers.collectAsStateWithLifecycle()
    val paseoConfig by viewModel.paseoBackend.connectionConfig.collectAsStateWithLifecycle()
    val paseoConnected by viewModel.paseoBackend.connected.collectAsStateWithLifecycle()
    val chatVisualStyle by ChatDisplayPrefs.visualStyle.collectAsStateWithLifecycle()

    val mode = ChatAgentMode(currentConv)
    val listedConversationId = remember(conversations, currentConv?.id) {
        currentConv?.id?.takeIf { id -> conversations.any { it.id == id } }
    }
    val isReadOnlyChat = currentConv?.readOnly == true
    val selectedModelId = if (mode.isPaseo) {
        if (currentConv?.id?.startsWith("paseo-draft:") == true) currentConv?.modelId.orEmpty()
        else viewModel.paseoBackend.sessionControls.collectAsStateWithLifecycle().value[currentConv?.id]?.model.orEmpty()
    } else providerSelectedModelId
    val quotaSummary = if (mode.isAgy) viewModel.quotaSummary.collectAsStateWithLifecycle().value else null
    val preferredModelName = if (mode.isAgy) viewModel.preferredModelName.collectAsStateWithLifecycle().value else viewModel.preferredModelName.value
    val showTopContext = showContextUsage &&
        contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE &&
        contextNavStyle.usesBottomWorkspace

    var settingsRequest by remember { mutableStateOf<ChatSettingsRequest?>(null) }
    var showArtifactsDrawer by rememberSaveable { mutableStateOf(false) }
    var showClaudeLogin by remember { mutableStateOf(false) }
    var showClaudeUsage by remember { mutableStateOf(false) }
    var showModelSelector by remember(currentConv?.id, currentConv?.acpProvider,
        currentConv?.paseoProvider, currentConv?.agent ?: newChatAgent) {
        mutableStateOf(false)
    }
    var showAccountsDialog by remember { mutableStateOf(false) }
    var showLocalTerminalDialog by rememberSaveable { mutableStateOf(false) }
    var showPaseoWorkspaceDialog by rememberSaveable { mutableStateOf(false) }
    var showLocalToolsInstallDialog by remember { mutableStateOf(false) }
    var showLocalServerOutputDialog by remember { mutableStateOf(false) }
    var showProjectPickerDialog by remember { mutableStateOf(false) }
    var projectContextWorkspace by remember { mutableStateOf<String?>(null) }
    var showGitCloneDialog by remember { mutableStateOf(false) }
    var showWorkspaceFolderBrowserDialog by remember { mutableStateOf(false) }
    var showCloudProjects by remember { mutableStateOf(false) }
    var showCloudCreate by remember { mutableStateOf(false) }
    var showCloudPreview by remember { mutableStateOf(false) }
    var cloudPreviewInApp by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var showCloudRunCommand by remember { mutableStateOf(false) }
    var isInitialGracePeriod by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { delay(3500); isInitialGracePeriod = false }

    var paseoTurnBehavior by remember(currentConv?.id) { mutableStateOf("steer") }
    var paseoDelegateParent by remember { mutableStateOf<String?>(null) }
    var showRawPayloadDialog by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var showSessionStats by remember(currentConv?.id, newChatAgent) { mutableStateOf(false) }
    var telemetryFocusMessage by remember(currentConv?.id, newChatAgent) { mutableStateOf<ChatMessage?>(null) }
    LaunchedEffect(showSessionStats, currentConv?.id) {
        if (showSessionStats && currentConv?.agent == AgentKind.CLAUDE &&
            currentConv?.paseo != true && currentConv?.acpProvider == null) {
            viewModel.claudeBackend.refreshContextUsage()
        }
    }
    var nativeChildrenConversation by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var nativeLiveChildId by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var showCodexGoal by remember(currentConv?.id) { mutableStateOf(false) }
    var showCodexBackgroundTerminals by remember(currentConv?.id) { mutableStateOf(false) }
    var showAttachmentSelector by remember(currentConv?.id) { mutableStateOf(false) }
    var showDshSessionRefDialog by remember(currentConv?.id) { mutableStateOf(false) }
    var showDshTrajectoryDialog by remember(currentConv?.id) { mutableStateOf(false) }
    var showDshGoalDialog by remember(currentConv?.id) { mutableStateOf(false) }
    val dshTrajectory by viewModel.dshBackend.trajectory.collectAsStateWithLifecycle()
    var attachmentAnchor by remember { mutableStateOf<androidx.compose.ui.unit.IntRect?>(null) }
    var showAttachFromFiles by remember(currentConv?.id) { mutableStateOf(false) }
    var showStopConfirmDialog by remember(currentConv?.id) { mutableStateOf(false) }
    var visibleRunSnapshot by remember(currentConv?.id) { mutableStateOf<ai.antigem.domain.model.AgentRunSnapshot?>(null) }
    var dockedQuestionId by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var bottomDockHeight by remember { mutableIntStateOf(0) }
    var pendingMessageAction by remember(currentConv?.id) { mutableStateOf<PendingMessageAction?>(null) }
    var restoreSheetFor by remember(currentConv?.id, currentConv?.workspaceUri, currentConv?.agent) {
        mutableStateOf<Pair<ChatMessage, ai.antigem.data.checkpoint.CheckpointSummary>?>(null)
    }
    var showModelPopover by remember(currentConv?.id) { mutableStateOf(false) }
    var composerWidthPx by remember { mutableIntStateOf(0) }
    var activeMarkdownDoc by remember { mutableStateOf<Pair<String, String>?>(null) }
    var activeFileDetailsPath by remember { mutableStateOf<String?>(null) }

    ChatScreenGlobalEffects(
        viewModel = viewModel,
        drawerState = drawerState,
        isVisible = isVisible,
        conversations = conversations,
        systemCanSend = systemConnectionState.canSend,
        cloudEnabled = cloudEnabled,
        onOpenOpenCodeProviders = {
            settingsRequest = ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS)
        }
    )

    val statuses = rememberChatAgentStatuses(
        viewModel = viewModel,
        currentConv = currentConv,
        mode = mode,
        selectedModelId = selectedModelId,
        systemConnectionState = systemConnectionState,
        isInitialGracePeriod = isInitialGracePeriod,
        isVisible = isVisible,
        onOpenSettings = { settingsRequest = it },
        onShowClaudeLogin = { showClaudeLogin = true },
        onResetNativeChildren = { nativeChildrenConversation = null; nativeLiveChildId = null },
    )

    val subagentRoot = currentConv?.takeIf {
        !it.paseo && it.acpProvider == null &&
            (it.agent == AgentKind.CLAUDE || it.agent == AgentKind.OPENCODE || it.agent == AgentKind.DSH)
    }?.id
    val chatSubagents = if (subagentRoot == null) emptyList() else remember(conversations, subagentRoot) {
        val byParent = conversations.filter { it.parentConversationId != null }.groupBy { it.parentConversationId }
        val seen = HashSet<String>()
        val out = ArrayList<ai.antigem.domain.model.Conversation>()
        fun collect(id: String) {
            byParent[id].orEmpty().forEach { c -> if (seen.add(c.id)) { out.add(c); collect(c.id) } }
        }
        collect(subagentRoot)
        out.sortedByDescending { it.createdAt }
    }

    val paseoSubmissions = if (mode.isPaseo) {
        key(currentConv?.id) {
            val id = currentConv?.id
            val focused = remember(viewModel, id) {
                viewModel.paseoBackend.submissions.map { submissions ->
                    submissions.values.filter { it.conversationId == id }.associateBy { it.id }
                }.distinctUntilChanged()
            }
            focused.collectAsStateWithLifecycle(initialValue = emptyMap()).value
        }
    } else emptyMap()
    val messages = remember(canonicalMessages, paseoSubmissions) {
        if (paseoSubmissions.isEmpty()) canonicalMessages else {
            val nativeIds = canonicalMessages.mapTo(HashSet()) { it.id }
            val userTexts = if (paseoSubmissions.values.any { it.initial })
                canonicalMessages.filter { it.role == MessageRole.USER }.mapTo(HashSet()) { it.content }
            else emptySet()
            canonicalMessages + paseoSubmissions.values
                .filter { it.id !in nativeIds && (!it.initial || it.text !in userTexts) }
                .map { pending ->
                    ChatMessage(
                        id = pending.id, conversationId = pending.conversationId,
                        role = MessageRole.USER, content = pending.text,
                        createdAt = pending.createdAt, attachments = pending.attachments
                    )
                }
        }
    }
    val paseoPermission = if (mode.isPaseo) {
        key(currentConv?.id) {
            val id = currentConv?.id
            val focused = remember(viewModel, id) {
                viewModel.paseoBackend.permissions.map { permissions ->
                    permissions.values.firstOrNull { it.agentId == id }
                }.distinctUntilChanged()
            }
            focused.collectAsStateWithLifecycle(initialValue = null).value
        }
    } else null
    val paseoSelection = paseoConfig.selection
    val paseoChatUsage = if (mode.isPaseo) {
        val focusedUsage by viewModel.focusedPaseoUsage.collectAsStateWithLifecycle()
        focusedUsage?.takeIf { it.first == currentConv?.id }?.second
    } else null
    val paseoQuotaAgent = currentConv?.id?.takeIf { mode.isPaseo && !it.startsWith("paseo-draft:") }
    var paseoQuota by remember(paseoQuotaAgent, paseoConnected, selectedModelId) {
        mutableStateOf<ai.antigem.domain.model.ModelQuota?>(null)
    }
    LaunchedEffect(paseoQuotaAgent, paseoConnected, selectedModelId, isActivelyRunning) {
        val id = paseoQuotaAgent
        if (id != null && paseoConnected && !isActivelyRunning) {
            try {
                paseoQuota = viewModel.paseoBackend.loadChatQuota(id, selectedModelId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (cancelled is kotlinx.coroutines.TimeoutCancellationException) paseoQuota = null else throw cancelled
            } catch (_: Exception) {
                paseoQuota = null
            }
        }
    }

    val draftState = rememberChatDraftState(viewModel, currentConv?.id)
    val attachmentActions = rememberChatAttachmentActions(viewModel)
    val effectiveSlashCommands = rememberChatSlashCommands(
        mode, currentConv, backendControls, listedConversationId, agyHubUrl,
        systemConnectionState.isHubOnline, paseoConnected, viewModel,
    )

    val claudeModelInfos = if (mode.isClaude) viewModel.claudeBackend.modelInfos.collectAsStateWithLifecycle().value else emptyList()
    val modelNameOf: (String) -> String = remember(mode.isClaude, claudeModelInfos, availableModels) {
        val names = mutableMapOf<String, String>()
        if (mode.isClaude) {
            claudeModelInfos.filter { it.value != "default" }.forEach { m -> m.resolvedModel?.let { names.putIfAbsent(it, m.displayName) } }
            claudeModelInfos.forEach { m -> names.putIfAbsent(m.value, m.displayName) }
        } else {
            availableModels.forEach { m -> names.putIfAbsent(m.id, m.displayName); names.putIfAbsent(m.key, m.displayName) }
        }
        { id -> if (mode.isClaude) names[id]?.takeIf { it.isNotBlank() } ?: id.removePrefix("claude-") else names[id] ?: id }
    }
    val convKey = currentConv?.id ?: "empty"
    val shouldFoldTools = chatDisplayPolicy.mode != ai.antigem.domain.model.ChatDisplayMode.DETAILED
    val foldMinimum = if (defaultFoldMinimum <= 0) 0 else defaultFoldMinimum
    var expandedToolRuns by remember(convKey) { mutableStateOf(emptySet<String>()) }
    val feedItems by rememberChatFeedItems(
        convKey, FeedInput(messages, selectedModelId, modelNameOf, chatDisplayPolicy, foldMinimum,
            planInComposer = currentConv != null && !isReadOnlyChat)
    )
    val scrollState = rememberChatListScrollState(convKey, feedItems)
    val showWorkingRow = rememberChatTailWorkingRow(
        convKey = convKey,
        messages = messages,
        activeRunState = activeRunState,
        isActivelyRunning = isActivelyRunning,
        feedItems = feedItems,
        pendingNativeInteraction = (mode.isClaude && statuses.claudePending.isNotEmpty()) ||
            (mode.isOpenCode && statuses.openCodePending.isNotEmpty()) ||
            (mode.isCodex && statuses.codexPending.isNotEmpty()) ||
            (mode.isDsh && (statuses.dshPendingApprovals.isNotEmpty() || statuses.dshPendingQuestions.isNotEmpty())) ||
            (mode.isPaseo && paseoPermission != null),
    )
    val currentModel = chatDisplayModel(
        mode, currentConv, paseoSelection, paseoProviders, selectedModelId,
        availableModels, enabledModels, preferredModelName, isRefreshingModels,
        statuses.claudeModelsFailed, statuses.openCodeModelsFailed, statuses.codexModelsFailed,
        statuses.dshModelsFailed,
    )
    val currentQuota = if (mode.isPaseo) paseoQuota else quotas.find { it.modelId == selectedModelId }

    val conversationBackStack = rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver(
            save = { it.toList() },
            restore = { mutableStateListOf<String>().apply { addAll(it) } }
        )
    ) { mutableStateListOf<String>() }
    val saveCurrentScroll: () -> Unit = {
        saveVisibleConversationScroll(currentConv?.id, feedItems.isNotEmpty(), scrollState.listState, scrollState.isAtBottom)
    }
    val navigateBackConversation: () -> Unit = {
        popConversationBackStack(conversationBackStack, conversations)?.let { previousId ->
            saveCurrentScroll()
            viewModel.selectConversation(previousId)
        }
    }
    BackHandler(enabled = isVisible && showArtifactsDrawer) { showArtifactsDrawer = false }
    BackHandler(enabled = isVisible && conversationBackStack.isNotEmpty() && !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open && !showArtifactsDrawer) {
        navigateBackConversation()
    }

    val linkHandlers = rememberChatLinkHandlers(
        viewModel = viewModel,
        conversations = conversations,
        currentConv = currentConv,
        drawerState = drawerState,
        listState = scrollState.listState,
        feedSize = feedItems.size,
        isAtBottom = scrollState.isAtBottom,
        conversationBackStack = conversationBackStack,
        saveCurrentScroll = saveCurrentScroll,
        onNavigateToIde = onNavigateToIde,
        onNavigateToFiles = onNavigateToFiles,
        onPreviewMarkdown = { activeMarkdownDoc = it },
        onShowFileDetails = { activeFileDetailsPath = it },
    )

    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexChatBackend.AppCommand) -> Unit = { cmd ->
        when (cmd) {
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MODEL_PICKER -> showModelSelector = true
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.GOAL -> showCodexGoal = true
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.SUBAGENTS -> {
                nativeLiveChildId = null
                nativeChildrenConversation = currentConv?.id
            }
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.BACKGROUND_TERMINALS -> showCodexBackgroundTerminals = true
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.SETTINGS ->
                settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.CODEX)
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MCP -> {
                settingsRequest = ChatSettingsRequest(
                    codexPage = ai.antigem.ui.codex.CodexSettingsPage.MCP,
                    codexMcpThreadId = currentConv?.id?.takeIf { mode.isCodex && !it.startsWith("codex-new-") && currentConv?.isCloud != true }
                )
            }
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.NEW_CHAT -> viewModel.startNewChat(AgentKind.CODEX)
        }
    }
    val handleClaudeCommand: (ai.antigem.data.agent.claude.ClaudeAppCommand) -> Unit = { cmd ->
        when (cmd) {
            ai.antigem.data.agent.claude.ClaudeAppCommand.Usage -> showClaudeUsage = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.Context -> {
                telemetryFocusMessage = null
                showSessionStats = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.ModelPicker -> showModelSelector = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp -> {
                settingsRequest = ChatSettingsRequest(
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
    }
    val openAgyConfig: (Boolean, ai.antigem.ui.settings.SettingsSection) -> Unit = { useAcp, section ->
        if (useAcp && currentConv?.sessionId?.isNotBlank() == true && statuses.agyAcpSessionRuntimeId == null) {
            AppToastHelper.showToast("AGY 会话所属运行环境尚未读取。", ChatToastType.INFO)
        } else {
            settingsRequest = ChatSettingsRequest(
                section = section,
                agyUseAcp = useAcp,
                agyConfigRuntimeId = statuses.agyAcpSessionRuntimeId.takeIf { useAcp },
                agyConfigWorkspace = currentConv?.workspaceUri.takeIf { useAcp },
            )
        }
    }

    val paseoDraft = currentConv?.id?.startsWith("paseo-draft:") == true
    val boundPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == currentConv?.paseoWorkspaceId }
    val conversationDirectory = currentConv?.workspaceUri.orEmpty().removePrefix("file://")
    val usesAppProject = paseoDraft && paseoConfig.mode == PaseoConnectionMode.AUTO
    val defaultPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == paseoSelection.workspaceId }
    val reviewConversationId = listedConversationId?.takeIf {
        mode.isAgy && !isReadOnlyChat && currentConv?.isCloud != true && systemConnectionState.isHubOnline
    }
    var nativeReviewOpen by remember(reviewConversationId, agyHubUrl) { mutableStateOf(false) }
    var nativeTerminalsOpen by remember(reviewConversationId, agyHubUrl) { mutableStateOf(false) }
    val canOpenCodexSessionActions = !isReadOnlyChat && mode.isCodex &&
        currentConv?.sessionId?.isNotBlank() == true && currentConv?.isCloud != true

    val timelineUiState = ChatTimelineUiState(
        currentConv = currentConv,
        conversations = conversations,
        messages = messages,
        canonicalMessages = canonicalMessages,
        feedItems = feedItems,
        artifacts = artifacts,
        attachments = attachments,
        messageCheckpoints = messageCheckpoints,
        expandedToolRuns = expandedToolRuns,
        activeConversationKey = draftState.activeConversationKey,
        agyHubUrl = agyHubUrl,
        isAgyChat = mode.isAgy,
        isClaudeChat = mode.isClaude,
        isOpenCodeChat = mode.isOpenCode,
        isCodexChat = mode.isCodex,
        isDshChat = mode.isDsh,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        systemConnectionState = systemConnectionState,
        conversationError = conversationError,
        connectingAcp = mode.isAcp && backendControls?.conversationId == currentConv?.id &&
            backendControls?.connection == ai.antigem.data.agent.AgentConnection.CONNECTING,
        engineStatus = statuses.engineStatus(mode),
        paseoSubmissions = paseoSubmissions,
        effectiveSlashCommands = effectiveSlashCommands,
        slashTrigger = draftState.slashTrigger,
        mentionTrigger = draftState.mentionTrigger,
        isAtBottom = scrollState.isAtBottom,
        shouldAutoScroll = scrollState.shouldAutoScroll,
        isUserDragging = scrollState.isUserDragging,
        showScrollButton = scrollState.showScrollButton,
        showWorkingRow = showWorkingRow && !isReadOnlyChat,
        visibleRunSnapshot = visibleRunSnapshot,
        dockedQuestionId = dockedQuestionId,
        showToolResults = chatDisplayPolicy.showToolResults,
        backgroundTaskCount = activeRunState.takeIf { it.conversationId == currentConv?.id }?.backgroundTaskCount
    )
    val timelineCallbacks = ChatTimelineCallbacks(
        handleClaudeCommand = handleClaudeCommand,
        handleCodexCommand = handleCodexCommand,
        onOpenLocalServerOutput = { showLocalServerOutputDialog = true },
        onShowRawPayload = { showRawPayloadDialog = it },
        onOpenReplyTelemetry = { msg ->
            telemetryFocusMessage = msg
            showSessionStats = true
        },
        onPendingMessageAction = { pendingMessageAction = it },
        onRestoreCheckpoint = { restoreSheetFor = it },
        onOpenArtifactsDrawer = { showArtifactsDrawer = true },
        onSetExpandedToolRuns = { expandedToolRuns = it },
        onUserSentMessage = scrollState.onUserSentMessage,
        onResumeFollowTail = scrollState.onResumeFollowTail,
        onPauseFollowTail = scrollState.onPauseFollowTail,
        onOpenBackgroundTasks = when {
            reviewConversationId != null -> { { nativeTerminalsOpen = true } }
            canOpenCodexSessionActions -> { { showCodexBackgroundTerminals = true } }
            else -> null
        },
        onOpenAgyNativeChild = { childId ->
            if (mode.isAcp && !isReadOnlyChat) {
                nativeLiveChildId = childId
                nativeChildrenConversation = currentConv?.id
            }
        },
        onOpenCodexNativeChild = { childId ->
            if (mode.isCodex) {
                nativeLiveChildId = childId
                nativeChildrenConversation = currentConv?.id
            }
        },
        onQuote = { quoted ->
            if (quoted.isNotBlank() && !isReadOnlyChat) {
                val limit = 12000
                val excerpt = quoted.take(limit) + if (quoted.length > limit) "\n" + context.getString(R.string.agclio_gesture_quote_truncated) else ""
                val reference = excerpt.lines().joinToString("\n") { "> $it" }
                val draft = draftState.inputState.text.toString()
                draftState.inputState.setTextAndPlaceCursorAtEnd(listOf(draft.trimEnd(), reference).filter { it.isNotBlank() }.joinToString("\n\n") + "\n\n")
                AppToastHelper.showToast(context.getString(R.string.agclio_gesture_quote_added), ChatToastType.SUCCESS)
            }
        }
    )
    val composerUiState = ChatComposerUiState(
        currentConv = currentConv,
        draftAgent = newChatAgent,
        routedControls = backendControls,
        messages = messages,
        attachments = attachments,
        chatSubagents = chatSubagents,
        cloudProjects = cloudProjects,
        claudePending = statuses.claudePending,
        openCodePending = statuses.openCodePending,
        codexPending = statuses.codexPending,
        claudeStartup = statuses.claudeStartup,
        claudeChatState = statuses.claudeChatState,
        claudeState = statuses.claudeState,
        openCodeState = statuses.openCodeChatState,
        codexState = statuses.codexEffectiveState,
        paseoConnected = paseoConnected,
        paseoPermission = paseoPermission,
        paseoProviders = paseoProviders,
        paseoSelection = paseoSelection,
        paseoChatUsage = paseoChatUsage,
        paseoTurnBehavior = paseoTurnBehavior,
        shouldFoldTools = shouldFoldTools,
        activeConversationKey = draftState.activeConversationKey,
        selectedModelId = selectedModelId,
        currentModel = currentModel,
        currentQuota = currentQuota,
        enabledModels = enabledModels,
        navStyle = contextNavStyle,
        systemConnectionState = systemConnectionState,
        isAgyChat = mode.isAgy,
        isClaudeChat = mode.isClaude,
        isOpenCodeChat = mode.isOpenCode,
        isCodexChat = mode.isCodex,
        isDshChat = mode.isDsh,
        dshConnected = statuses.dshConnected,
        dshRuntimeStatus = statuses.dshRuntimeStatus,
        dshAccountState = statuses.dshAccountState,
        dshPendingApprovals = statuses.dshPendingApprovals,
        dshPendingQuestions = statuses.dshPendingQuestions,
        isPaseoChat = mode.isPaseo,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        isBackgroundActive = isBackgroundActive,
        serverRestarting = statuses.currentRestarting,
        agyNotInstalled = statuses.agyNotInstalled && mode.isAgy,
        activeRunState = activeRunState,
        activeContextState = activeContextState,
        isAttachmentMenuOpen = showAttachmentSelector,
        isModelPopoverOpen = showModelPopover,
        showModelQuota = showModelQuota,
        showContextUsage = showContextUsage && !showTopContext,
        contextAtComposerTop = contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_TOP
    )
    val composerCallbacks = ChatComposerCallbacks(
        openClaudeSetup = statuses.openClaudeSetup,
        handleClaudeCommand = handleClaudeCommand,
        handleCodexCommand = handleCodexCommand,
        showToast = { msg, type -> AppToastHelper.showToast(msg, type) },
        onOpenClaudeLogin = statuses.openClaudeChatLogin,
        onOpenCloudProjects = { showCloudProjects = true },
        onOpenCloudPreview = { showCloudPreview = true },
        onOpenCloudRunCommand = { showCloudRunCommand = true },
        onOpenModelSelector = { showModelSelector = true },
        onSetModelPopoverOpen = { showModelPopover = it },
        onOpenAcpSettings = { settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGENTS) },
        onOpenAttachmentSelector = {
            showModelPopover = false
            showAttachmentSelector = !showAttachmentSelector
        },
        onOpenStopConfirm = { showStopConfirmDialog = true },
        onSetPaseoDelegateParent = { paseoDelegateParent = it },
        onSetPaseoFoldOverride = { fold ->
            viewModel.updateChatDisplayPolicy(chatDisplayPolicy.copy(mode = if (fold == false)
                ai.antigem.domain.model.ChatDisplayMode.DETAILED else ai.antigem.domain.model.ChatDisplayMode.STANDARD))
        },
        onSetPaseoTurnBehavior = { paseoTurnBehavior = it },
        onSetExpandedToolRuns = { expandedToolRuns = it },
        onUserSentMessage = scrollState.onUserSentMessage,
        onOpenChatTelemetry = {
            telemetryFocusMessage = null
            showSessionStats = true
        },
        onOpenTerminal = onNavigateToTerminal,
        onOpenCodexGoal = { showCodexGoal = true }
    )

    val agentStepPending = !statuses.hasChosenAgents && (isLocalToolsInstalled || AuthPreferences.currentRemoteMode)
    val launcherStepPending = !hasSeenTerminalLauncherOnboarding
    var setupSteps by remember { mutableIntStateOf(0) }
    LaunchedEffect(agentStepPending, launcherStepPending) {
        if (agentStepPending && launcherStepPending) setupSteps = 2
    }

    CompositionLocalProvider(
        LocalChatVisualStyle provides chatVisualStyle,
        LocalChatDisplayMode provides chatDisplayPolicy.mode,
        LocalFileLinkHandler provides linkHandlers.fileLinkHandler,
        androidx.compose.ui.platform.LocalUriHandler provides linkHandlers.safeUriHandler
    ) {
        if (nativeReviewOpen && reviewConversationId != null) {
            AgyHubReviewDialog(reviewConversationId) { nativeReviewOpen = false }
        }
        if (nativeTerminalsOpen && reviewConversationId != null) {
            AgyHubTerminalsSheet(reviewConversationId) { nativeTerminalsOpen = false }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = isVisible && settingsRequest == null,
                drawerContent = {
                    ChatHistoryDrawerHost(
                        viewModel = viewModel,
                        drawerState = drawerState,
                        listState = scrollState.listState,
                        conversations = conversations,
                        enabledAgents = statuses.enabledAgents,
                        currentConv = currentConv,
                        systemConnectionState = systemConnectionState,
                        conversationError = conversationError,
                        isActivelyRunning = isActivelyRunning,
                        feedItems = feedItems,
                        onOpenSettings = { settingsRequest = ChatSettingsRequest() },
                        onOpenPaseoSettings = { settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.PASEO) },
                        onOpenAccounts = { showAccountsDialog = true },
                        onOpenProjects = { showProjectPickerDialog = true },
                        onOpenProjectInstructions = { projectContextWorkspace = it },
                        onNavigateToTerminal = onNavigateToTerminal,
                        onNavigateToFiles = onNavigateToFiles,
                        isAtBottom = scrollState.isAtBottom,
                        onClearConversationBackStack = { conversationBackStack.clear() },
                        onRemoveConversationFromBackStack = { id -> conversationBackStack.removeAll { it.equals(id, ignoreCase = true) } }
                    )
                }
            ) {
                ChatNativeOverlaysHost(
                    viewModel = viewModel,
                    currentConv = currentConv,
                    mode = mode,
                    statuses = statuses,
                    newChatAgent = newChatAgent,
                    conversationDirectory = conversationDirectory,
                    isActivelyRunning = isActivelyRunning,
                    showCodexBackgroundTerminals = showCodexBackgroundTerminals,
                    onDismissCodexBackgroundTerminals = { showCodexBackgroundTerminals = false },
                    showCodexGoal = showCodexGoal,
                    onDismissCodexGoal = { showCodexGoal = false },
                    nativeChildrenConversation = nativeChildrenConversation,
                    nativeLiveChildId = nativeLiveChildId,
                    onDismissNativeChildren = { nativeChildrenConversation = null; nativeLiveChildId = null },
                )
                ChatPaseoDialogsHost(
                    paseoBackend = viewModel.paseoBackend,
                    currentConv = currentConv,
                    isPaseoChat = mode.isPaseo,
                    paseoDraft = paseoDraft,
                    boundPaseoWorkspace = boundPaseoWorkspace,
                    conversationDirectory = conversationDirectory,
                    showWorkspaceDialog = showPaseoWorkspaceDialog,
                    onDismissWorkspaceDialog = { showPaseoWorkspaceDialog = false },
                    delegateParentId = paseoDelegateParent,
                    onDismissDelegateDialog = { paseoDelegateParent = null }
                )
                PendingAgyLoginDialogsHost(
                    agyBackend = viewModel.agyBackend,
                    onForwardLoginCallback = { url, cb -> viewModel.forwardLoginCallback(url, cb) }
                )
                val overlayHeader = feedItems.isNotEmpty() && (!mode.isPaseo || conversationError.isNullOrBlank())
                val isGestureSwipeNav = contextNavStyle == ai.antigem.data.preferences.ChatNavStyle.GESTURE_SWIPE_CAPSULE
                val isDarkTheme = isAppInDarkTheme()
                val topBarActiveAgent = if (mode.isPaseo) {
                    ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider) ?: newChatAgent
                } else {
                    currentConv?.agent ?: newChatAgent
                }
                var topCapsuleDragPx by remember { mutableFloatStateOf(0f) }
                val smoothTopCapsuleDragPx by animateFloatAsState(
                    targetValue = if (isGestureSwipeNav) topCapsuleDragPx else 0f,
                    animationSpec = if (topCapsuleDragPx != 0f || AgclioDesign.reducedMotion) {
                        androidx.compose.animation.core.snap()
                    } else {
                        AppMotion.Springs.snappy()
                    },
                    label = "chat_viewport_capsule_parallax"
                )
                val topAmbientGlowColor by animateColorAsState(
                    targetValue = agentAmbientGlowColor(topBarActiveAgent),
                    animationSpec = if (AgclioDesign.reducedMotion) androidx.compose.animation.core.snap() else tween(AppMotion.Durations.SLOW),
                    label = "chat_top_ambient_glow"
                )
                val topAmbientGlowGain by animateFloatAsState(
                    targetValue = agentAmbientGlowGain(topBarActiveAgent),
                    animationSpec = if (AgclioDesign.reducedMotion) androidx.compose.animation.core.snap() else tween(AppMotion.Durations.SLOW),
                    label = "chat_top_ambient_glow_gain"
                )
                val ambientGlow = if (isGestureSwipeNav) {
                    rememberDsAmbientGlow(
                        animate = isVisible && (!overlayHeader || isActivelyRunning),
                        running = isActivelyRunning
                    )
                } else null
                DsMaterialHost {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        if (ambientGlow != null) {
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(320.dp)
                                    .align(Alignment.TopCenter)
                            ) {
                                val cx = size.width * 0.5f + smoothTopCapsuleDragPx * 0.65f
                                ambientGlow.draw(
                                    scope = this,
                                    glowColor = topAmbientGlowColor,
                                    lumaGain = topAmbientGlowGain,
                                    isDarkTheme = isDarkTheme,
                                    cx = cx,
                                    glowHeightPx = size.height
                                )
                            }
                        }
                    Scaffold(
                        snackbarHost = {},
                        topBar = {
                            if (isTopBarVisible) {
                                Box {
                                    Box(Modifier.matchParentSize().dsTopEdgeMaterial(
                                        base = if (isGestureSwipeNav && !overlayHeader) Color.Transparent else MaterialTheme.colorScheme.background,
                                        backdrop = isVisible && overlayHeader
                                    ))
                                    if (ambientGlow != null && overlayHeader) {
                                        Canvas(
                                            Modifier.matchParentSize()
                                        ) {
                                            val cx = size.width * 0.5f + smoothTopCapsuleDragPx * 0.65f
                                            ambientGlow.draw(
                                                scope = this,
                                                glowColor = topAmbientGlowColor,
                                                lumaGain = topAmbientGlowGain,
                                                isDarkTheme = isDarkTheme,
                                                cx = cx,
                                                glowHeightPx = 320.dp.toPx(),
                                                fadeHeaderEdge = true
                                            )
                                        }
                                    }
                                    ChatTopBar(
                                        viewModel = viewModel,
                                        drawerState = drawerState,
                                        currentConv = currentConv,
                                        conversations = conversations,
                                        messages = messages,
                                        isPaseoChat = mode.isPaseo,
                                        paseoDraft = paseoDraft,
                                        boundPaseoWorkspace = boundPaseoWorkspace,
                                        defaultPaseoWorkspace = defaultPaseoWorkspace,
                                        conversationDirectory = conversationDirectory,
                                        usesAppProject = usesAppProject,
                                        cloudProjects = cloudProjects,
                                        agentEntries = statuses.agentEntries,
                                        systemConnectionState = systemConnectionState,
                                        isLocalToolsInstalled = isLocalToolsInstalled,
                                        onSaveCurrentScroll = saveCurrentScroll,
                                        conversationBackStack = conversationBackStack,
                                        onClearConversationBackStack = { conversationBackStack.clear() },
                                        onNavigateBackConversation = navigateBackConversation,
                                        onOpenProjectPicker = { showProjectPickerDialog = true },
                                        onOpenPaseoWorkspaceDialog = { showPaseoWorkspaceDialog = true },
                                        onOpenChatTelemetry = {
                                            telemetryFocusMessage = null
                                            showSessionStats = true
                                        },
                                        sessionStatsOpen = showSessionStats,
                                        onDismissSessionStats = {
                                            showSessionStats = false
                                            telemetryFocusMessage = null
                                        },
                                        focusTelemetryMessage = telemetryFocusMessage,
                                        onViewRawPayload = { showRawPayloadDialog = it },
                                        showTopContext = showTopContext,
                                        longPressOpensModel = capsuleLongPress == ai.antigem.data.preferences.CapsuleLongPressAction.MODEL && !isReadOnlyChat,
                                        onOpenModelPicker = { showModelSelector = true },
                                        contextState = activeContextState,
                                        sessionUsage = activeSessionUsage,
                                        reportedUsage = activeReportedUsage,
                                        onOpenNativeReview = reviewConversationId?.let { { nativeReviewOpen = true } },
                                        onOpenNativeTerminals = reviewConversationId?.let { { nativeTerminalsOpen = true } },
                                        onOpenLocalServerOutput = { showLocalServerOutputDialog = true },
                                        enabledAgents = statuses.enabledAgents,
                                        newChatAgent = newChatAgent,
                                        onPickAgent = viewModel::setNewChatAgent,
                                        onOpenAcpSettings = { settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGENTS) },
                                        onCapsuleDragOffsetChange = { topCapsuleDragPx = it }
                                    )
                                }
                            }
                        },
                        containerColor = Color.Transparent,
                        contentWindowInsets = WindowInsets.statusBars
                    ) { paddingValues ->
                        val layoutDirection = LocalLayoutDirection.current
                        val hasPaseoError = mode.isPaseo && !conversationError.isNullOrBlank()
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    start = paddingValues.calculateStartPadding(layoutDirection),
                                    end = paddingValues.calculateEndPadding(layoutDirection),
                                    top = if (hasPaseoError) paddingValues.calculateTopPadding() else 0.dp,
                                    bottom = paddingValues.calculateBottomPadding()
                                )
                        ) {
                            if (mode.isPaseo && !conversationError.isNullOrBlank()) {
                                Text(conversationError.orEmpty(), modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            val overlayPadding = with(density) { bottomDockHeight.toDp() }
                            val capsuleDragFraction = (abs(smoothTopCapsuleDragPx) / with(density) { 84.dp.toPx() }).coerceIn(0f, 1f)
                            Box(
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            ) {
                                ChatTimeline(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .graphicsLayer {
                                            if (smoothTopCapsuleDragPx != 0f) {
                                                translationX = smoothTopCapsuleDragPx * 0.42f
                                                alpha = 1f - capsuleDragFraction * 0.22f
                                                val s = 1f - capsuleDragFraction * 0.015f
                                                scaleX = s
                                                scaleY = s
                                            }
                                        }
                                        .dsMaterialSource(isVisible),
                                    viewModel = viewModel,
                                    listState = scrollState.listState,
                                    emptyScrollState = scrollState.emptyScrollState,
                                    inputState = draftState.inputState,
                                    state = timelineUiState,
                                    callbacks = timelineCallbacks,
                                    bottomOverlayPadding = overlayPadding,
                                    topOverlayPadding = if (hasPaseoError) 0.dp else paddingValues.calculateTopPadding()
                                )
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .onSizeChanged { bottomDockHeight = it.height }
                                        .navigationBarsPadding()
                                        .imePadding()
                                ) {
                                    ChatComposerArea(
                                        viewModel = viewModel,
                                        inputState = draftState.inputState,
                                        chatInputFocusRequester = scrollState.chatInputFocusRequester,
                                        fileLinkHandler = linkHandlers.fileLinkHandler,
                                        state = composerUiState,
                                        callbacks = composerCallbacks,
                                        composerWidthPx = composerWidthPx,
                                        onComposerWidthChanged = { composerWidthPx = it },
                                        onAttachmentAnchorChanged = { attachmentAnchor = it },
                                        onDockedQuestionChanged = { dockedQuestionId = it },
                                        onTurnStatusChanged = { visibleRunSnapshot = it },
                                        workspacePicker = { close ->
                                            ChatWorkspacePicker(
                                                viewModel, currentConv, conversations, mode.isAgy, mode.isPaseo, cloudEnabled,
                                                cloudProjects, usedProjects, close,
                                                onOpenWorkspaceFolderBrowser = { showWorkspaceFolderBrowserDialog = true },
                                                onOpenGitClone = { showGitCloneDialog = true },
                                                onOpenCloudCreate = { showCloudCreate = true },
                                                onOpenCloudProjects = { showCloudProjects = true },
                                                onOpenProjectInstructions = { projectContextWorkspace = it },
                                                inline = true
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                    }
                }
            }

            ChatCloudDialogsHost(
                currentConv = currentConv,
                messages = messages,
                showCloudProjects = showCloudProjects,
                showCloudCreate = showCloudCreate,
                onDismissCloudProjects = { showCloudProjects = false; showCloudCreate = false },
                onStartChatInCloudProject = viewModel::startCloudChat,
                showCloudPreview = showCloudPreview,
                onDismissCloudPreview = { showCloudPreview = false },
                cloudPreviewInApp = cloudPreviewInApp,
                onOpenCloudPreviewInApp = { cloudPreviewInApp = it },
                onDismissCloudPreviewInApp = { cloudPreviewInApp = null },
                showCloudRunCommand = showCloudRunCommand,
                onDismissCloudRunCommand = { showCloudRunCommand = false },
                onRunCloudCommand = { cmd ->
                    viewModel.sendMessage(ai.antigem.ui.cloud.cloudRunCommandPrompt(cmd))
                    scrollState.onUserSentMessage()
                }
            )
            projectContextWorkspace?.let { workspace ->
                ai.antigem.ui.settings.ProjectContextSheet(
                    workspace = workspace,
                    onDismiss = { projectContextWorkspace = null }
                )
            }
            CompositionLocalProvider(
                ai.antigem.ui.components.LocalChatComposerWidth provides
                    composerWidthPx.takeIf { it > 0 }?.let { with(density) { it.toDp() } }
            ) {
                ChatModelSheetsHost(
                    currentConv = currentConv,
                    routedControls = backendControls,
                    isClaudeChat = mode.isClaude,
                    isCodexChat = mode.isCodex,
                    isOpenCodeChat = mode.isOpenCode,
                    isDshChat = mode.isDsh,
                    isPaseoChat = mode.isPaseo,
                    claudeBackend = viewModel.claudeBackend,
                    claudeAccount = viewModel.claudeAccount,
                    codexBackend = viewModel.codexBackend,
                    openCodeBackend = viewModel.openCodeBackend,
                    dshBackend = viewModel.dshBackend,
                    paseoBackend = viewModel.paseoBackend,
                    selectedModelId = selectedModelId,
                    enabledModels = enabledModels,
                    quotas = quotas,
                    quotaSummary = quotaSummary,
                    isRefreshingModels = isRefreshingModels,
                    showModelSelector = showModelSelector,
                    onRefreshQuotas = { viewModel.refreshQuotas(force = true, showToastFeedback = false) },
                    onSelectModel = viewModel::selectModelForConversation,
                    onReconnectControls = viewModel::reconnectChatControls,
                    onOpenCodexSettings = { settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.CODEX) },
                    onOpenOpenCodeProviders = { settingsRequest = ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS) },
                    onOpenDshSettings = {
                        settingsRequest = ChatSettingsRequest(
                            section = ai.antigem.ui.settings.SettingsSection.DSH_PAGE,
                            dshPage = ai.antigem.ui.dsh.DshSettingsPage.ACCOUNT
                        )
                    },
                    onOpenPaseoSettings = { settingsRequest = ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.PASEO) },
                    onDismissModelSelector = { showModelSelector = false }
                )
            }
            ChatSettingsOverlay(
                request = settingsRequest,
                isVisible = isVisible,
                viewModel = viewModel,
                statuses = statuses,
                onInstallLocalTools = { showLocalToolsInstallDialog = true },
                onNavigateToTerminal = onNavigateToTerminal,
                onDismiss = { settingsRequest = null },
            )
            ChatClaudeDialogsHost(
                claudeAccount = viewModel.claudeAccount,
                claudeBackend = viewModel.claudeBackend,
                showLogin = showClaudeLogin,
                onDismissLogin = { showClaudeLogin = false },
                showUsage = showClaudeUsage,
                onDismissUsage = { showClaudeUsage = false }
            )
            if (agentStepPending) {
                ai.antigem.ui.agents.AgentChoiceDialog(step = 1, total = if (launcherStepPending) 2 else 1) { viewModel.applyAgents(it) }
            }
            if (statuses.isApplyingAgents) {
                ai.antigem.ui.agents.AgentsApplyingDialog()
            }
            ChatAccountsDialogHost(
                visible = showAccountsDialog,
                viewModel = viewModel,
                statuses = statuses,
                drawerState = drawerState,
                onOpenSettings = { settingsRequest = it },
                onDismiss = { showAccountsDialog = false },
            )
            ChatCheckpointAndActionDialogsHost(
                viewModel = viewModel,
                currentConv = currentConv,
                mode = mode,
                isReadOnlyChat = isReadOnlyChat,
                isActivelyRunning = isActivelyRunning,
                newChatEmpty = messages.isEmpty(),
                messageCheckpoints = messageCheckpoints,
                restoreSheetFor = restoreSheetFor,
                onSetRestoreSheetFor = { restoreSheetFor = it },
                pendingMessageAction = pendingMessageAction,
                onClearPendingMessageAction = { pendingMessageAction = null },
                inputState = draftState.inputState,
                onUserSentMessage = scrollState.onUserSentMessage,
            )
            ChatUtilityDialogsHost(
                viewModel = viewModel,
                currentConv = currentConv,
                conversations = conversations,
                messages = messages,
                artifacts = artifacts,
                isAgyChat = mode.isAgy,
                isPaseoChat = mode.isPaseo,
                hasChosenAgents = statuses.hasChosenAgents,
                cloudEnabled = cloudEnabled,
                cloudProjects = cloudProjects,
                usedProjects = usedProjects,
                showStopConfirmDialog = showStopConfirmDialog,
                onDismissStopConfirm = { showStopConfirmDialog = false },
                showLocalTerminalDialog = showLocalTerminalDialog,
                onDismissLocalTerminal = { showLocalTerminalDialog = false },
                showLocalServerOutputDialog = showLocalServerOutputDialog,
                onDismissLocalServerOutput = { showLocalServerOutputDialog = false },
                showLocalToolsInstallDialog = showLocalToolsInstallDialog,
                onDismissLocalToolsInstall = { showLocalToolsInstallDialog = false },
                showRawPayloadDialog = showRawPayloadDialog,
                onDismissRawPayload = { showRawPayloadDialog = null },
                showAttachmentSelector = showAttachmentSelector,
                attachmentAnchor = attachmentAnchor,
                onDismissAttachmentSelector = { showAttachmentSelector = false },
                onOpenSkills = {
                    val draft = draftState.inputState.text.toString()
                    if (findSlashTrigger(draft) == null) {
                        val separator = if (draft.isEmpty() || draft.last().isWhitespace()) "" else " "
                        draftState.inputState.setTextAndPlaceCursorAtEnd("$draft$separator/")
                    }
                    runCatching { scrollState.chatInputFocusRequester.requestFocus() }
                },
                onOpenMcp = when {
                    isReadOnlyChat || mode.isPaseo -> null
                    mode.isClaude -> { { handleClaudeCommand(ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp) } }
                    mode.isCodex -> { { handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MCP) } }
                    mode.isOpenCode -> { {
                        settingsRequest = ChatSettingsRequest(
                            openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.MCP,
                            openCodeMcpConversation = currentConv
                        )
                    } }
                    mode.isDsh -> { {
                        settingsRequest = ChatSettingsRequest(
                            dshPage = ai.antigem.ui.dsh.DshSettingsPage.MCP
                        )
                    } }
                    mode.isAgy || (statuses.isAgyAcpChat && !AuthPreferences.currentRemoteMode) -> { {
                        openAgyConfig(statuses.isAgyAcpChat, ai.antigem.ui.settings.SettingsSection.MCP)
                    } }
                    else -> null
                },
                onOpenNativeCli = null,
                onOpenNativeChildren = if (!isReadOnlyChat && currentConv?.sessionId?.isNotBlank() == true &&
                    currentConv?.isCloud != true && (mode.isCodex || mode.isAcp)) {
                    { nativeLiveChildId = null; nativeChildrenConversation = currentConv?.id }
                } else null,
                allowCodexPersistentMode = canOpenCodexSessionActions,
                onOpenCodexGoal = if (canOpenCodexSessionActions) {
                    { handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.GOAL) }
                } else null,
                onOpenCodexBackgroundTerminals = if (canOpenCodexSessionActions) {
                    { handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.BACKGROUND_TERMINALS) }
                } else null,
                paseoFoldLabel = if (mode.isPaseo && messages.isNotEmpty()) {
                    stringResource(if (shouldFoldTools) R.string.paseo_composer_show_steps else R.string.paseo_composer_fold_steps)
                } else null,
                onTogglePaseoFold = if (mode.isPaseo && messages.isNotEmpty()) {
                    {
                        viewModel.updateChatDisplayPolicy(chatDisplayPolicy.copy(mode = if (!shouldFoldTools)
                            ai.antigem.domain.model.ChatDisplayMode.STANDARD else ai.antigem.domain.model.ChatDisplayMode.DETAILED))
                        expandedToolRuns = emptySet()
                    }
                } else null,
                onDelegatePaseoTask = currentConv?.id?.takeIf {
                    mode.isPaseo && paseoConnected && !it.startsWith("paseo-draft:")
                }?.let { delegateId ->
                    { paseoDelegateParent = delegateId }
                },
                onOpenDshSessionRef = if (!isReadOnlyChat && (!AuthPreferences.isRemoteEndpoint() || mode.isDsh)) {
                    { showDshSessionRefDialog = true }
                } else null,
                onOpenDshTrajectory = if (mode.isDsh && !isReadOnlyChat && !dshTrajectory.isEmpty) {
                    { showDshTrajectoryDialog = true }
                } else null,
                onOpenDshGoal = if (mode.isDsh && !isReadOnlyChat) {
                    { showDshGoalDialog = true }
                } else null,
                showAttachFromFiles = showAttachFromFiles,
                onOpenAttachFromFiles = { showAttachFromFiles = true },
                onDismissAttachFromFiles = { showAttachFromFiles = false },
                showProjectPickerDialog = showProjectPickerDialog,
                onDismissProjectPicker = { showProjectPickerDialog = false },
                onOpenProjectInstructions = { projectContextWorkspace = it },
                showGitCloneDialog = showGitCloneDialog,
                onOpenGitClone = { showGitCloneDialog = true },
                onDismissGitClone = { showGitCloneDialog = false },
                showWorkspaceFolderBrowserDialog = showWorkspaceFolderBrowserDialog,
                onOpenWorkspaceFolderBrowser = { showWorkspaceFolderBrowserDialog = true },
                onDismissWorkspaceFolderBrowser = { showWorkspaceFolderBrowserDialog = false },
                showArtifactsDrawer = showArtifactsDrawer,
                onDismissArtifactsDrawer = { showArtifactsDrawer = false },
                activeFileDetailsPath = activeFileDetailsPath,
                onDismissFileDetails = { activeFileDetailsPath = null },
                activeMarkdownDoc = activeMarkdownDoc,
                onOpenMarkdownDoc = { activeMarkdownDoc = it },
                onDismissMarkdownDoc = { activeMarkdownDoc = null },
                onOpenCloudProjects = { showCloudProjects = true },
                onOpenCloudCreate = { showCloudCreate = true },
                fileLinkOpener = linkHandlers.fileLinkOpener,
                onTakePhotoClick = attachmentActions.onTakePhotoClick,
                photoPickerLauncher = attachmentActions.pickerLauncher,
                filePickerLauncher = attachmentActions.pickerLauncher,
                agentStepPending = agentStepPending,
                launcherStepPending = launcherStepPending,
                setupSteps = setupSteps,
                onNavigateToIde = onNavigateToIde,
                onNavigateToTerminal = onNavigateToTerminal,
                onNavigateToFiles = onNavigateToFiles
            )
            if (showDshSessionRefDialog && !isReadOnlyChat) {
                UnifiedThreadReferenceDialog(
                    dshBackend = if (mode.isDsh) viewModel.dshBackend else null,
                    currentConversationId = currentConv?.id,
                    onSelectDshNativeMention = { mention ->
                        showDshSessionRefDialog = false
                        draftState.inputState.edit {
                            val prefix = if (length > 0 && !asCharSequence().endsWith(" ")) " " else ""
                            append("$prefix$mention ")
                        }
                    },
                    onAttachUnifiedThread = { thread ->
                        showDshSessionRefDialog = false
                        scope.launch {
                            viewModel.attachThreadReference(
                                threadId = thread.id,
                                title = thread.title,
                                sourceAgent = thread.primaryAgent,
                            ).onSuccess {
                                AppToastHelper.showToast("已附加历史对话引用：${thread.title.ifBlank { "历史对话" }}", ChatToastType.SUCCESS)
                            }.onFailure { err ->
                                AppToastHelper.showToast(err.message ?: "无法引用该历史对话。", ChatToastType.ERROR)
                            }
                        }
                    },
                    onDismiss = { showDshSessionRefDialog = false },
                )
            }
            if (showDshTrajectoryDialog && mode.isDsh) {
                ai.antigem.ui.dsh.DshTrajectoryDialog(
                    snapshot = dshTrajectory,
                    onDismiss = { showDshTrajectoryDialog = false }
                )
            }
            if (showDshGoalDialog && mode.isDsh && !isReadOnlyChat) {
                ai.antigem.ui.dsh.DshGoalDialog(
                    backend = viewModel.dshBackend,
                    onDismiss = { showDshGoalDialog = false }
                )
            }
        }
    }
} // End of fun ChatScreen

// Skip removed history entries while preserving the empty-history loading fallback.
internal fun popConversationBackStack(
    stack: MutableList<String>,
    conversations: List<ai.antigem.domain.model.Conversation>,
): String? {
    while (stack.isNotEmpty()) {
        val id = stack.removeAt(stack.lastIndex)
        if (conversations.isEmpty() || conversations.any { it.id.equals(id, ignoreCase = true) }) return id
    }
    return null
}

internal fun saveVisibleConversationScroll(
    id: String?,
    hasFeedItems: Boolean,
    listState: LazyListState,
    isAtBottom: Boolean,
) {
    if (id.isNullOrBlank() || !hasFeedItems) return
    ConversationScrollCache.save(id, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
}

enum class MessageActionType { EDIT, RETRY }
data class PendingMessageAction(val type: MessageActionType, val message: ChatMessage)

/** A `/command` being typed (no space after it yet): where its `/` is, the text after it, and whether only blanks precede it. */
internal data class SlashTrigger(val index: Int, val query: String, val nothingBefore: Boolean)

internal fun findSlashTrigger(text: CharSequence): SlashTrigger? {
    val index = text.lastIndexOf('/')
    val isCommand = index == 0 || (index > 0 && text[index - 1].isWhitespace())
    return if (isCommand && !text.subSequence(index, text.length).contains(' ')) {
        SlashTrigger(index, text.subSequence(index + 1, text.length).toString(), text.subSequence(0, index).isBlank())
    } else null
}

/** An `@file` mention being typed (no space after it yet): where its `@` is and the text after it. */
internal data class MentionTrigger(val index: Int, val query: String)

/**
 * A file link from a chat as a full path: a relative one ([Foo.kt](src/Foo.kt), as VS Code chats write them) is a file
 * in the chat's project folder (on the phone, or on the PC / server the bridge runs on).
 */
internal data class ChatSourceReference(val path: String, val line: Int? = null, val column: Int = 1)

private val SOURCE_LINE_FRAGMENT = Regex("""#L(\d+)(?:-L\d+)?$""", RegexOption.IGNORE_CASE)
private val SOURCE_LINE_SUFFIX = Regex(""":(\d+)(?::(\d+))?$""")

internal fun parseChatSourceReference(raw: String): ChatSourceReference {
    val fileUri = raw.startsWith("file://", true)
    val value = if (fileUri) raw.substring(7) else raw
    val match = SOURCE_LINE_FRAGMENT.find(value) ?: SOURCE_LINE_SUFFIX.find(value)
    val path = match?.let { value.substring(0, it.range.first) } ?: value
    val line = match?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    val column = match?.groupValues?.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
    return ChatSourceReference(android.net.Uri.decode(path), line, column)
}

internal fun resolveChatFileLink(path: String, workspaceUri: String?, home: String? = null): String {
    if (path.startsWith("/") || path.isBlank()) return path
    if (path == "~" && home != null) return home
    val homeRelative = home != null && path.startsWith("~/")
    val base = (if (homeRelative) home else workspaceUri)?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return path
    val relative = if (homeRelative) path.removePrefix("~/") else path
    val parts = ArrayDeque(base.split('/').filter { it.isNotEmpty() })
    for (seg in relative.split('/')) {
        when (seg) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeLast()
            else -> parts.addLast(seg)
        }
    }
    return "/" + parts.joinToString("/")
}
