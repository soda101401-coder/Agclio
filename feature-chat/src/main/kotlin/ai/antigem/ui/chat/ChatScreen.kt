package ai.antigem.ui.chat

import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToast
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.collectAsState
import ai.antigem.data.daemon.FileNode
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolType
import ai.antigem.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.ui.components.ActiveContextSummaryCard
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.ChatTelemetryDialog
import ai.antigem.ui.components.LiveSummarizingCard
import ai.antigem.ui.components.MessageBubble
import ai.antigem.ui.components.RawPayloadDialog
import ai.antigem.ui.components.TerminalInspectorDialog
import ai.antigem.ui.components.LocalTerminalDialog
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.settings.LocalToolsInstallDialog
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.ui.drawer.ChatHistoryDrawer
import ai.antigem.ui.models.ModelSelectorBottomSheet
import ai.antigem.ui.models.ThinkingSelectorBottomSheet
import ai.antigem.ui.settings.SettingsDialog
import ai.antigem.ui.components.MarkdownBlock
import ai.antigem.ui.components.MarkdownBlockView
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.UserMessageBubble
import ai.antigem.ui.components.AssistantMessageFooter
import ai.antigem.ui.components.ThinkingAccordion
import ai.antigem.ui.components.ConnectionStatusBadge
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.FileDetailsDialog
import ai.antigem.ui.components.MarkdownDocViewerModal
import ai.antigem.ui.components.SharedChatViewerModal
import ai.antigem.ui.components.SharedChatLoadingDialog
import ai.antigem.ui.components.ProjectPickerDialog
import ai.antigem.ui.components.ToolCallExpansionCache
import ai.antigem.ui.components.CodeBlockExpansionCache
import android.app.Activity
import ai.antigem.ui.drawer.ArtifactsDrawerContent
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.interaction.MutableInteractionSource
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import ai.antigem.ui.cloud.cloudProjectsSection

enum class ScrollDirection { UP, DOWN }



@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(),
    isInFloatingWindow: Boolean = false,
    onOpenFullScreen: () -> Unit = {},
    onMinimizeWindow: () -> Unit = {},
    onNavigateToIde: () -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToBrowser: () -> Unit = {},
    // null where that screen doesn't exist (the floating chat window): its header icon is then hidden
    onNavigateToNotes: (() -> Unit)? = null,
    onNavigateToFiles: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    // Paseo agents are ordinary chat rows in AntiGem; the daemon owns their lifecycle.
    val openNativeTeam: () -> Unit = {
        val current = viewModel.currentConversation.value
        val projectPath = IdeDaemonManager.activeProject.value?.path
            ?: current?.takeUnless { it.paseo || it.isCloud }?.workspaceUri.orEmpty()
        viewModel.startPaseoChat(projectPath)
        scope.launch { drawerState.close() }
    }
    // The history surface tracks the screen width, so turning the phone (e.g. a landscape full-screen video)
    // changes its width; the drawer then moves to whichever position is nearest and can open by itself.
    // Remember where it was before the width changed and put it back once the new layout is in.
    val drawerScreenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val drawerValueBeforeResize = remember(drawerScreenWidthDp) { drawerState.targetValue }
    LaunchedEffect(drawerScreenWidthDp) {
        withFrameNanos { }
        withFrameNanos { }
        if (drawerState.currentValue != drawerValueBeforeResize && !drawerState.isAnimationRunning) {
            drawerState.snapTo(drawerValueBeforeResize)
        }
    }
    var showArtifactsDrawer by rememberSaveable { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppForegrounded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val currentConv by viewModel.currentConversation.collectAsState()
    // a Claude Code subagent's transcript: it can only be read
    val isReadOnlyChat = currentConv?.readOnly == true
    // subagents of the chat on screen (and theirs), newest first: the agents chip of the Claude strip
    val chatSubagents = remember(conversations, currentConv?.id) {
        val root = currentConv?.id
        if (root == null) emptyList() else {
            val byParent = conversations.filter { it.parentConversationId != null }.groupBy { it.parentConversationId }
            val seen = HashSet<String>()
            val out = ArrayList<ai.antigem.domain.model.Conversation>()
            fun collect(id: String) {
                byParent[id].orEmpty().forEach { c -> if (seen.add(c.id)) { out.add(c); collect(c.id) } }
            }
            collect(root)
            out.sortedByDescending { it.createdAt }
        }
    }
    val newChatAgent by viewModel.newChatAgent.collectAsState()
    val isPaseoChat = currentConv?.paseo == true
    val backendControls by viewModel.activeControls.collectAsState()
    val isAcpChat = currentConv?.acpProvider != null || backendControls?.conversationId?.let { it == currentConv?.id } == true
    val isClaudeChat = !isAcpChat && !isPaseoChat && currentConv?.agent == ai.antigem.domain.model.AgentKind.CLAUDE
    val isOpenCodeChat = !isAcpChat && !isPaseoChat && currentConv?.agent == ai.antigem.domain.model.AgentKind.OPENCODE
    val isCodexChat = !isAcpChat && !isPaseoChat && currentConv?.agent == ai.antigem.domain.model.AgentKind.CODEX
    /** The chat on screen is Antigravity's (its hub, bridge banners and sign-in apply). */
    val isAgyChat = !isAcpChat && !isPaseoChat && !isClaudeChat && !isOpenCodeChat && !isCodexChat
    val openCodeBackend = viewModel.openCodeBackend
    val openCodePending by openCodeBackend.pendingPermissions.collectAsState()
    val openCodeState by openCodeBackend.state.collectAsState()
    val openCodeStatus by openCodeBackend.status.collectAsState()
    val openCodeModelsError by openCodeBackend.modelsError.collectAsState()
    val openCodeConnected by openCodeBackend.connectedProviders.collectAsState()
    val openCodeModelCount = openCodeBackend.availableModels.collectAsState().value.size
    var openOpenCodeSettings by remember { mutableStateOf(false) }
    // the OpenCode page Settings opens on (OpenCode CLI for the Install button, Providers from the model picker)
    var openCodeSettingsPage by remember { mutableStateOf<ai.antigem.ui.opencode.OpenCodeSettingsPage?>(null) }
    LaunchedEffect(Unit) {
        openCodeBackend.toasts.collect {
            ai.antigem.ui.components.AppToastHelper.showToast(it, ai.antigem.ui.components.ChatToastType.INFO)
        }
    }
    val codexBackend = viewModel.codexBackend
    val codexPending by codexBackend.pendingApprovals.collectAsState()
    val codexState by codexBackend.state.collectAsState()
    val codexStatus by codexBackend.status.collectAsState()
    val codexAccount by codexBackend.account.collectAsState()
    val codexModelsError by codexBackend.modelsError.collectAsState()
    val codexLimits by codexBackend.rateLimits.collectAsState()
    var openCodexSettings by remember { mutableStateOf(false) }
    // the Codex page Settings opens on (Account & CLI for the Install button and Sign in, MCP for /mcp)
    var codexSettingsPage by remember { mutableStateOf<ai.antigem.ui.codex.CodexSettingsPage?>(null) }
    LaunchedEffect(Unit) {
        codexBackend.toasts.collect {
            ai.antigem.ui.components.AppToastHelper.showToast(it, ai.antigem.ui.components.ChatToastType.INFO)
        }
    }
    val isFreshNewChat = currentConv == null || currentConv?.title == "New Chat"
    val pickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = { agent -> viewModel.setNewChatAgent(agent) }
    val claudeBackend = viewModel.claudeBackend
    val claudePending by claudeBackend.pendingPermissions.collectAsState()
    val claudeStatus by viewModel.claudeAccount.status.collectAsState()
    val claudeSlashCommands by claudeBackend.slashCommands.collectAsState()
    var showClaudeLogin by remember { mutableStateOf(false) }
    var claudeSettingsPage by remember { mutableStateOf<ai.antigem.ui.claude.ClaudeSettingsPage?>(null) }
    val claudeSettingsDeps = remember(viewModel) {
        ai.antigem.ui.claude.ClaudeSettingsDeps(viewModel.claudeAccount, viewModel.claudeConfig, viewModel.claudeBackend, viewModel.claudePrefs)
    }
    LaunchedEffect(Unit) {
        viewModel.claudeAccount.messages.collect {
            ai.antigem.ui.components.AppToastHelper.showToast(it, ai.antigem.ui.components.ChatToastType.INFO)
        }
    }
    val canonicalMessages by viewModel.messages.collectAsStateWithLifecycle()
    val paseoSubmissions = if (isPaseoChat) {
        val submissions by viewModel.paseoBackend.submissions.collectAsState()
        val id = currentConv?.id
        remember(submissions, id) { submissions.values.filter { it.conversationId == id }.associateBy { it.id } }
    } else emptyMap()
    val messages = remember(canonicalMessages, paseoSubmissions) {
        if (paseoSubmissions.isEmpty()) canonicalMessages else canonicalMessages + paseoSubmissions.values
            .filter { pending -> canonicalMessages.none {
                it.id == pending.id || (pending.initial && it.role == ai.antigem.domain.model.MessageRole.USER && it.content == pending.text)
            } }
            .map { pending ->
                ai.antigem.domain.model.ChatMessage(
                    id = pending.id, conversationId = pending.conversationId,
                    role = ai.antigem.domain.model.MessageRole.USER, content = pending.text,
                    createdAt = pending.createdAt, attachments = pending.attachments
                )
            }
    }
    val artifacts by viewModel.artifacts.collectAsState()
    val providerSelectedModelId by viewModel.selectedModelId.collectAsState()
    val selectedModelId = if (isPaseoChat) currentConv?.modelId.orEmpty() else providerSelectedModelId
    val availableModels by viewModel.availableModels.collectAsState()
    val modelDisplayNames = remember(availableModels) {
        buildMap {
            availableModels.forEach { model ->
                put(model.id, model.displayName)
                if (model.key.isNotBlank()) putIfAbsent(model.key, model.displayName)
            }
        }
    }
    val enabledModels by viewModel.enabledModels.collectAsState()
    val isRefreshingModels by viewModel.isRefreshingModels.collectAsState()
    val quotas by viewModel.quotas.collectAsState()
    val projectId by viewModel.projectId.collectAsState()
    val isDevModeEnabled by viewModel.isDevModeEnabled.collectAsState()
    val isServerOnline by viewModel.isServerOnline.collectAsState()
    val conversationError by viewModel.conversationError.collectAsState()
    val activeInstances by viewModel.activeInstances.collectAsState()
    val isActivelyRunning by viewModel.isCurrentChatActivelyRunning.collectAsState()
    val isBackgroundActive by viewModel.isCurrentChatBackgroundActive.collectAsState()
    val quotaSummary by viewModel.quotaSummary.collectAsState()
    val preferredModelName by viewModel.preferredModelName.collectAsState()
    val isLocalToolsEnabled by viewModel.isLocalToolsEnabled.collectAsState(initial = false)
    val isLocalToolsInstalled by viewModel.isLocalToolsInstalled.collectAsState(initial = false)
    val useSshTerminal by viewModel.useSshTerminal.collectAsState(initial = false)
    // the floating theme picker opened from the sidebar's palette button
    var showExitFromSettings by remember { mutableStateOf(false) }
    val agyHubUrl by viewModel.agyHubUrl.collectAsState(initial = AuthPreferences.currentHubUrl)
    val groupChatsByWorkspace by viewModel.groupChatsByWorkspace.collectAsState()
    val showModelQuota by viewModel.authPreferences.showModelQuota.collectAsState(initial = true)
    val showContextUsage by viewModel.authPreferences.showContextUsage.collectAsState(initial = true)
    val showArchivedChats by viewModel.showArchivedChats.collectAsState()
    val chatHeaderItems by viewModel.chatHeaderItems.collectAsState()
    val hasSeenTerminalLauncherOnboarding by viewModel.authPreferences.hasSeenTerminalLauncherOnboarding.collectAsState(initial = true)
    val systemConnectionState by viewModel.systemConnectionState.collectAsState()
    val isNetworkConnected by viewModel.isNetworkConnectedState.collectAsState()
    val isAnyGenerationOrTaskActive by viewModel.isAnyGenerationOrTaskActive.collectAsState()
    val screenAwakeReasons by viewModel.screenAwakeReasons.collectAsState()
    var screenAwakeInfoOpen by remember { mutableStateOf(false) }

    DisposableEffect(isAnyGenerationOrTaskActive) {
        val window = (context as? Activity)?.window
        if (isAnyGenerationOrTaskActive) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Avoid right-edge floating switcher overlapping the history drawer or empty new-chat screen
    ai.antigem.ui.components.SuppressFloatingSwitcher(
        active = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open || messages.isEmpty()
    )

    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            viewModel.onDrawerOpened()
        }
    }

    var showModelSelector by remember { mutableStateOf(false) }
    var showThinkingSelector by remember { mutableStateOf(false) }
    var paseoTurnBehavior by remember(currentConv?.id) { mutableStateOf("steer") }
    var showPaseoApprovalSelector by remember { mutableStateOf(false) }
    var showTerminalInspector by remember { mutableStateOf(false) }
    var showLocalTerminalDialog by rememberSaveable { mutableStateOf(false) }
    var showPaseoWorkspaceDialog by rememberSaveable { mutableStateOf(false) }
    var paseoDelegateParent by remember { mutableStateOf<String?>(null) }
    val paseoPermissions by viewModel.paseoBackend.permissions.collectAsState()
    val paseoPermission = paseoPermissions.values.firstOrNull { it.agentId == currentConv?.id }
    val paseoWorkspaces by viewModel.paseoBackend.workspaces.collectAsState()
    val paseoProviders by viewModel.paseoBackend.providers.collectAsState()
    val paseoConfig by viewModel.paseoBackend.connectionConfig.collectAsState()
    val paseoSelection = paseoConfig.selection
    val paseoConnected by viewModel.paseoBackend.connected.collectAsState()
    var showLocalToolsInstallDialog by remember { mutableStateOf(false) }
    var showLocalServerOutputDialog by remember { mutableStateOf(false) }
    val serverStatus by ai.antigem.data.local.LocalServerManager.status.collectAsState()
    var showRawPayloadDialog by remember { mutableStateOf<String?>(null) }
    var showChatTelemetryDialog by remember { mutableStateOf(false) }
    var showDisplayPolicySheet by remember { mutableStateOf(false) }
    var showNativeCliTerminal by remember { mutableStateOf(false) }
    val activeRunState by viewModel.activeRunState.collectAsState()
    val activeContextState by viewModel.activeContextState.collectAsState()
    val activeSessionUsage by viewModel.activeSessionUsage.collectAsState()
    val chatDisplayPolicy by viewModel.chatDisplayPolicy.collectAsState()
    var showSettingsDialog by remember { mutableStateOf(false) }
    // an error card's "Reconnect in Settings" (an OpenCode account the provider rejected)
    LaunchedEffect(Unit) {
        ai.antigem.ui.opencode.OpenCodeUiEvents.openProviders.collect {
            openCodeSettingsPage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
            showSettingsDialog = true
        }
    }
    var showAttachmentSelector by remember { mutableStateOf(false) }
    var showAttachFromFiles by remember { mutableStateOf(false) }
    var showProjectPickerDialog by remember { mutableStateOf(false) }
    var showGitCloneDialog by remember { mutableStateOf(false) }
    var showWorkspaceFolderBrowserDialog by remember { mutableStateOf(false) }
    var showStopConfirmDialog by remember { mutableStateOf(false) }
    var isInitialGracePeriod by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(3500)
        isInitialGracePeriod = false
    }

    var requestedSettingsSection by remember { mutableStateOf<ai.antigem.ui.settings.SettingsSection?>(null) }

    // Antigravity cloud agents (Remote Agents): cloud projects, through the hub
    LaunchedEffect(Unit) { ai.antigem.data.agent.agy.AgyCloud.init(context) }
    val cloudProjects by ai.antigem.data.agent.agy.AgyCloud.projects.collectAsState()
    // off by default (Settings → Antigravity → Cloud agents): then nothing cloud is asked for or shown
    val cloudEnabled by ai.antigem.data.agent.agy.AgyCloud.enabled.collectAsState()
    LaunchedEffect(systemConnectionState.canSend, cloudEnabled) {
        if (systemConnectionState.canSend && cloudEnabled) ai.antigem.data.agent.agy.AgyCloud.refreshProjects()
    }
    var showCloudProjects by remember { mutableStateOf(false) }
    var showCloudCreate by remember { mutableStateOf(false) }
    var showCloudPreview by remember { mutableStateOf(false) }
    /** The in-app preview on screen: (cloud chat, port). */
    var cloudPreviewInApp by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var showCloudRunCommand by remember { mutableStateOf(false) }

    val pendingApprovals by viewModel.pendingApprovals.collectAsState()

    var currentToast by remember { mutableStateOf<ChatToast?>(null) }

    fun showToast(message: String, type: ChatToastType? = null) {
        val trimmed = message.trim()
        if (trimmed.isBlank()) return
        val resolvedType = type ?: run {
            val lower = trimmed.lowercase()
            when {
                lower.contains("success") || lower.contains("signed in") || lower.contains("logged in") ||
                lower.contains("saved") || lower.contains("switched") || lower.contains("copied") ||
                lower.contains("connected") || lower.contains("ready") -> ChatToastType.SUCCESS

                lower.contains("error") || lower.contains("fail") || lower.contains("cannot") ||
                lower.contains("can't") || lower.contains("invalid") || lower.contains("refused") ||
                lower.contains("timeout") || lower.contains("exception") || lower.contains("denied") -> ChatToastType.ERROR

                else -> ChatToastType.INFO
            }
        }
        currentToast = ChatToast(message = trimmed, type = resolvedType)
    }

    LaunchedEffect(currentToast) {
        if (currentToast != null) {
            delay(3500)
            currentToast = null
        }
    }

    val agyAuthInfo by viewModel.agyAuthInfo.collectAsState()
    val isAuthBusy by viewModel.isAuthBusy.collectAsState()

    // Per-agent health for the status dot, accounts, new-chat picker and empty chat (only enabled agents)
    val enabledAgents by viewModel.enabledAgents.collectAsState()
    val hasChosenAgents by viewModel.hasChosenAgents.collectAsState()
    val isApplyingAgents by viewModel.isApplyingAgents.collectAsState()
    val claudeStartup by claudeBackend.startupStatus.collectAsState()
    val claudeModelList by claudeBackend.availableModels.collectAsState()
    val claudeModelsError by claudeBackend.modelsError.collectAsState()
    val claudeModelsRefreshing by claudeBackend.isRefreshingModels.collectAsState()
    var showClaudeUsage by remember { mutableStateOf(false) }
    var showClaudeContext by remember { mutableStateOf(false) }
    val claudeState by viewModel.claudeAccount.state.collectAsState()
    // a chat on a custom provider's model needs no Claude login: it can send (and shows no sign-in prompt) signed out
    val claudeChatState = if (
        ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(selectedModelId).isNotEmpty() &&
        (claudeState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT || claudeState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNING_IN)
    ) ai.antigem.data.agent.claude.ClaudeStatus.READY else claudeState
    val claudeStatusError by viewModel.claudeAccount.statusError.collectAsState()
    // a reply failed because the Claude sign-in expired while the app stayed open: once the re-check confirms the
    // sign-out, show the sign-in (as after a fresh start) instead of only the error; custom-provider chats need no login
    val claudeNeedsLogin by claudeBackend.needsLogin.collectAsState()
    LaunchedEffect(claudeNeedsLogin, claudeChatState) {
        if (claudeNeedsLogin && isClaudeChat && claudeChatState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT) showClaudeLogin = true
    }
    val openClaudeSetup = {
        claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT
        showSettingsDialog = true
    }
    val serverRestarting = serverStatus is ai.antigem.data.local.LocalServerStatus.Starting ||
        serverStatus is ai.antigem.data.local.LocalServerStatus.Stopping
    val restartLocalServer = {
        ai.antigem.ui.components.AppToastHelper.showToast(if (AuthPreferences.currentRemoteMode) context.getString(R.string.main_ui_restarting_the_server_over_ssh) else context.getString(R.string.main_ui_restarting_the_local_server), ai.antigem.ui.components.ChatToastType.INFO)
        ai.antigem.data.local.LocalServerManager.restartServer(context)
    }
    val recheckClaude = {
        ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_checking_claude_code), ai.antigem.ui.components.ChatToastType.INFO)
        viewModel.claudeAccount.refreshStatus()
    }
    val agyCliInfo by ai.antigem.data.remote.BridgeInfo.agyCli.collectAsState()
    val agyNotInstalled = ai.antigem.ui.agents.agyNotInstalled(systemConnectionState, agyCliInfo)
    // installs right away; Settings → Antigravity → Account & CLI shows the progress (the hub starts when it is done)
    val installAgy = {
        ai.antigem.data.remote.BridgeInfo.installAgy()
        requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.AGY_CLI
        showSettingsDialog = true
    }
    val agyEntry = if (isAgyChat || ai.antigem.domain.model.AgentKind.AGY in enabledAgents) {
        ai.antigem.ui.agents.agyStatusEntry(
            state = systemConnectionState,
            authInfo = agyAuthInfo,
            isAuthBusy = isAuthBusy,
            inStartupGrace = isInitialGracePeriod,
            serverRestarting = serverRestarting,
            onSignIn = { viewModel.loginToAgyHub(force = true) },
            onCheckAuth = { viewModel.checkAgyAuthStatus(userInitiated = true) },
            onRetry = {
                ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_reconnecting_to_antigravity), ai.antigem.ui.components.ChatToastType.INFO)
                viewModel.retryConnections()
            },
            onRestartServer = restartLocalServer,
            notInstalled = agyNotInstalled,
            onInstall = installAgy
        )
    } else null
    val claudeEntry = if (isClaudeChat || ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents) {
        ai.antigem.ui.agents.claudeStatusEntry(
            state = claudeState,
            status = claudeStatus,
            error = claudeStatusError,
            serverRestarting = serverRestarting,
            onSignIn = { showClaudeLogin = true },
            onSetup = openClaudeSetup,
            onRestartServer = restartLocalServer,
            onRetry = recheckClaude
        )
    } else null
    val openCodeEntry = if (isOpenCodeChat || ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents) {
        ai.antigem.ui.agents.openCodeStatusEntry(
            state = openCodeState,
            status = openCodeStatus,
            serverRestarting = serverRestarting,
            // installs right away; Settings → OpenCode shows the progress
            onSetup = {
                viewModel.openCodeBackend.startCliJob("install")
                openCodeSettingsPage = ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER
                showSettingsDialog = true
            },
            onRestartServer = restartLocalServer,
            onRetry = { viewModel.openCodeBackend.retryConnections() }
        )
    } else null
    val codexEntry = if (isCodexChat || ai.antigem.domain.model.AgentKind.CODEX in enabledAgents) {
        ai.antigem.ui.agents.codexStatusEntry(
            state = codexState,
            status = codexStatus,
            account = codexAccount,
            serverRestarting = serverRestarting,
            // installs right away; Settings → Codex shows the progress
            onSetup = {
                codexBackend.startCliJob("install")
                codexSettingsPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                showSettingsDialog = true
            },
            // starts the sign-in; Settings → Codex shows the code or the browser link
            onSignIn = {
                codexBackend.startLogin(deviceCode = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
                codexSettingsPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                showSettingsDialog = true
            },
            onRestartServer = restartLocalServer,
            onRetry = { codexBackend.retryConnections() }
        )
    } else null
    val agentEntries = listOfNotNull(agyEntry, claudeEntry, openCodeEntry, codexEntry)
        .filter { it.agent in enabledAgents }

    // Codex's "/" commands that open a screen of the app instead of going to Codex
    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexChatBackend.AppCommand) -> Unit = { cmd ->
        when (cmd) {
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MODEL_PICKER -> showModelSelector = true
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.SETTINGS -> { openCodexSettings = true; showSettingsDialog = true }
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MCP -> {
                codexSettingsPage = ai.antigem.ui.codex.CodexSettingsPage.MCP
                showSettingsDialog = true
            }
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.NEW_CHAT -> viewModel.startNewChat(ai.antigem.domain.model.AgentKind.CODEX)
        }
    }

    // Slash commands Claude's CLI only shows in a terminal: the app opens its own screen instead
    val handleClaudeCommand: (ai.antigem.data.agent.claude.ClaudeAppCommand) -> Unit = { cmd ->
        when (cmd) {
            ai.antigem.data.agent.claude.ClaudeAppCommand.Usage -> showClaudeUsage = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.Context -> showClaudeContext = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.ModelPicker -> showModelSelector = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.MCP
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Settings -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.DEFAULTS
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.NewChat -> viewModel.startNewChat(ai.antigem.domain.model.AgentKind.CLAUDE)
            is ai.antigem.data.agent.claude.ClaudeAppCommand.Done ->
                ai.antigem.ui.components.AppToastHelper.showToast(cmd.message, ai.antigem.ui.components.ChatToastType.SUCCESS)
        }
    }
    var showAccountsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.authFeedbackMessage.collect { msg ->
            showToast(msg)
        }
    }

    LaunchedEffect(Unit) {
        ai.antigem.ui.components.AppToastHelper.toastFlow.collect { toast ->
            currentToast = toast
        }
    }

    val attachments by viewModel.attachments.collectAsState()

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.addAttachmentsFromUris(uris, context)
        }
    }

    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        if (success) {
            tempCameraUri?.let { uri ->
                viewModel.addAttachmentsFromUris(listOf(uri), context)
            }
        }
    }

    val launchCamera: () -> Unit = {
        try {
            val photoFile = File.createTempFile("camera_", ".jpg", context.cacheDir)
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                photoFile
            )
            tempCameraUri = uri
            cameraPhotoLauncher.launch(uri)
        } catch (e: Exception) {
            Log.e("ChatScreen", "Failed to launch camera", e)
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCamera()
        } else {
            launchCamera()
        }
    }

    val onTakePhotoClick: () -> Unit = {
        if (ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            launchCamera()
        } else {
            cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.addAttachmentsFromUris(uris, context)
        }
    }
    var activeConversationKey by remember { mutableStateOf(currentConv?.id ?: "new") }
    // The keyboard edits this buffer directly (like a native EditText). Holding the text as a TextFieldValue here made
    // every key press round-trip through this screen; with long text that lagged and some keyboards (e.g. Samsung)
    // lost track of the word being typed, merging words ("I a" -> "Ia").
    val inputState = remember {
        viewModel.getDraft(currentConv?.id ?: "new").let { TextFieldState(it.text, it.selection) }
    }

    LaunchedEffect(currentConv?.id) {
        val newKey = currentConv?.id ?: "new"
        if (newKey != activeConversationKey) {
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
            val draft = viewModel.getDraft(newKey)
            // Update conversation key and editor buffer atomically so snapshotFlow never observes (newKey, oldText).
            androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                activeConversationKey = newKey
                inputState.edit {
                    replace(0, length, draft.text)
                    selection = draft.selection
                }
            }
            ToolCallExpansionCache.setChat(newKey)
            CodeBlockExpansionCache.setChat(newKey)
        }
    }
    // Debounced, race-free in-memory draft sync:
    // - collectLatest cancels pending delayed writes when text changes or clears
    // - version check prevents a delayed write captured before clearDraft() from resurrecting stale text
    LaunchedEffect(inputState) {
        snapshotFlow {
            val key = activeConversationKey
            Triple(key, viewModel.draftVersion(key), TextFieldValue(inputState.text.toString(), inputState.selection))
        }
            .distinctUntilChanged()
            .collectLatest { (key, expectedVersion, value) ->
                if (value.text.isNotEmpty()) viewModel.onUserStartedTyping()
                delay(180L)
                if (key == activeConversationKey) {
                    viewModel.setDraftIfVersionMatches(key, value, expectedVersion)
                }
            }
    }
    // Flush draft immediately when leaving screen or backgrounding the app
    val draftLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(draftLifecycleOwner, inputState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
            }
        }
        draftLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            draftLifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
        }
    }
    // Run panel → "Send to chat": a run's command and output land in the message box (added after any draft), not sent
    if (!isInFloatingWindow) {
        val runHandoff by ai.antigem.data.run.RunPanel.chatHandoff.collectAsState()
        LaunchedEffect(runHandoff) {
            val text = runHandoff ?: return@LaunchedEffect
            val current = inputState.text.toString()
            inputState.setTextAndPlaceCursorAtEnd(if (current.isBlank()) text else current.trimEnd() + "\n\n" + text)
            ai.antigem.data.run.RunPanel.chatHandoff.value = null
        }
    }
    // The `/` and `@` popups depend only on the command / mention being typed, so ordinary typing doesn't redraw this screen
    val slashTrigger by remember {
        derivedStateOf {
            val text = inputState.text
            val index = text.lastIndexOf('/')
            val isCommand = index == 0 || (index > 0 && text[index - 1].isWhitespace())
            if (isCommand && !text.subSequence(index, text.length).contains(' ')) {
                SlashTrigger(index, text.subSequence(index + 1, text.length).toString(), text.subSequence(0, index).isBlank())
            } else null
        }
    }
    val mentionTrigger by remember {
        derivedStateOf {
            val text = inputState.text
            val index = text.lastIndexOf('@')
            if (index >= 0 && !text.subSequence(index + 1, text.length).contains(' ')) {
                MentionTrigger(index, text.subSequence(index + 1, text.length).toString())
            } else null
        }
    }
    var pendingMessageAction by remember { mutableStateOf<PendingMessageAction?>(null) }
    // Project checkpoints: the open chat's restore points, the "go back" sheet, and the one-time "track this project?"
    val messageCheckpoints by viewModel.messageCheckpoints.collectAsState()
    val checkpointSettings by ai.antigem.data.checkpoint.ProjectCheckpoints.settings.collectAsState()
    var restoreSheetFor by remember { mutableStateOf<Pair<ChatMessage, ai.antigem.data.checkpoint.CheckpointSummary>?>(null) }
    var trackProjectAsk by remember { mutableStateOf<ai.antigem.data.checkpoint.CheckpointProjectState?>(null) }
    val askedTrackProjects = remember { mutableSetOf<String>() }
    val newChatProjectPath = ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
    val newChatEmpty = messages.isEmpty()
    LaunchedEffect(newChatProjectPath, newChatEmpty, checkpointSettings?.mode, currentConv?.isCloud) {
        val path = newChatProjectPath ?: return@LaunchedEffect
        if (!newChatEmpty || currentConv?.isCloud == true) return@LaunchedEffect
        if (checkpointSettings?.mode != ai.antigem.data.checkpoint.CheckpointSettings.MODE_SELECTED) return@LaunchedEffect
        if (path in askedTrackProjects) return@LaunchedEffect
        delay(400) // the project picker closes first
        val st = ai.antigem.data.checkpoint.ProjectCheckpoints.projectState(path).getOrNull() ?: return@LaunchedEffect
        if (st.shouldAsk) {
            askedTrackProjects.add(path)
            trackProjectAsk = st
        }
    }
    val thinkingPref by viewModel.thinkingPreference.collectAsState()
    val isConversationsLoading by viewModel.isConversationsLoading.collectAsState()
    val hasReceivedInitialSync by viewModel.hasReceivedInitialSync.collectAsState()

    val allSlashCommands by ai.antigem.data.remote.SlashCommandsCache.commands.collectAsState()
    val codexSlashCommands by codexBackend.slashCommands.collectAsState()
    val openCodeSlashCommands by openCodeBackend.slashCommands.collectAsState()
    val paseoSlashCommands by viewModel.paseoBackend.slashCommands.collectAsState()
    // each agent's own list (what it really loads: the user's, the plugins' and the project's skills, its commands)
    val effectiveSlashCommands = when {
        isPaseoChat -> paseoSlashCommands
        isClaudeChat -> claudeSlashCommands
        isCodexChat -> codexSlashCommands
        isOpenCodeChat -> openCodeSlashCommands
        else -> allSlashCommands
    }

    // the "/" menu follows the open chat's project
    LaunchedEffect(currentConv?.id, currentConv?.workspaceUri, currentConv?.agent, currentConv?.paseo, currentConv?.paseoProvider, currentConv?.modelId, paseoConnected) {
        when {
            isPaseoChat -> viewModel.paseoBackend.refreshSlashCommands()
            isClaudeChat -> claudeBackend.refreshInfoForChat()
            isCodexChat -> codexBackend.refreshSkills(force = false)
            isOpenCodeChat -> openCodeBackend.refreshSlashCommands()
        }
    }

    LaunchedEffect(agyHubUrl, systemConnectionState) {
        if (systemConnectionState.isHubOnline) {
            ai.antigem.data.remote.SlashCommandsCache.getCommands(agyHubUrl)
            val curId = currentConv?.id
            val isExisting = currentConv != null && currentConv?.title != "New Chat" && conversations.any { it.id == currentConv?.id }
            if (!curId.isNullOrBlank() && curId != "new" && isExisting && messages.isEmpty()) {
                viewModel.startPersistentStream(curId)
            }
        }
    }

    // Granular block-level feed item expansion from pre-warmed background cache (0ms UI thread work)
    // model ids → display names for the "Switched to …" dividers (Claude: resolved ids; Antigravity: enum names)
    val claudeModelInfos by claudeBackend.modelInfos.collectAsState()
    val modelNameOf: (String) -> String = remember(isClaudeChat, claudeModelInfos, availableModels) {
        { id ->
            if (isClaudeChat) {
                (claudeModelInfos.firstOrNull { it.resolvedModel == id && it.value != "default" } ?: claudeModelInfos.firstOrNull { it.value == id })
                    ?.displayName?.takeIf { it.isNotBlank() } ?: id.removePrefix("claude-")
            } else {
                availableModels.firstOrNull { it.id == id || it.key == id }?.displayName ?: id
            }
        }
    }
    // Fresh LazyListState per conversation — restores saved position if returning, or initializes directly at bottom
    val convKey = currentConv?.id ?: "empty"
    DisposableEffect(convKey) {
        onDispose {
            if (convKey != "empty") ChatFeedCache.evictConversation(convKey)
        }
    }
    val defaultFoldMinimum by viewModel.authPreferences.completedToolFoldMinimum.collectAsState(initial = 0)
    var paseoFoldOverride by remember(convKey) { mutableStateOf<Boolean?>(null) }
    val shouldFoldTools = (if (isPaseoChat) paseoFoldOverride else null) ?: (defaultFoldMinimum >= 2)
    val foldMinimum = defaultFoldMinimum.takeIf { it >= 2 } ?: 2
    var expandedToolRuns by remember(convKey) { mutableStateOf(emptySet<String>()) }
    data class FeedInput(
        val messages: List<ChatMessage>,
        val model: String,
        val names: (String) -> String,
        val policy: ai.antigem.domain.model.ChatDisplayPolicy,
        val expanded: Set<String>,
        val minimum: Int,
        val isPaseoChat: Boolean,
        val paseoFoldOverride: Boolean?,
    )
    val feedInputs by rememberUpdatedState(
        FeedInput(messages, selectedModelId, modelNameOf, chatDisplayPolicy, expandedToolRuns, foldMinimum, isPaseoChat, paseoFoldOverride)
    )
    val feedItems by key(convKey) {
        produceState(emptyList<ChatFeedItem>()) {
            snapshotFlow { feedInputs }.conflate().collect { input ->
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val items = ChatFeedCache.buildFeedItems(input.messages, input.model, dividers = true, modelName = input.names)
                    val streamingReplies = input.messages.filter { it.isStreaming }.mapTo(HashSet()) { it.id }
                    val effectivePolicy = if (input.isPaseoChat && input.paseoFoldOverride == false) {
                        input.policy.copy(mode = ai.antigem.domain.model.ChatDisplayMode.DETAILED)
                    } else {
                        input.policy
                    }
                    applyDisplayPolicyAndFolding(
                        items = items,
                        streamingReplies = streamingReplies,
                        policy = effectivePolicy,
                        expandedKeys = input.expanded,
                        foldMinimum = input.minimum
                    )
                }
            }
        }
    }
    val hasFeedItems = feedItems.isNotEmpty()
    val initialSavedPos = remember(convKey) { ConversationScrollCache.get(convKey) }
    val listState = remember(convKey, hasFeedItems) {
        val savedPos = ConversationScrollCache.get(convKey)
        if (savedPos != null) {
            LazyListState(
                firstVisibleItemIndex = savedPos.index.coerceIn(0, maxOf(0, feedItems.size)),
                firstVisibleItemScrollOffset = savedPos.offset
            )
        } else {
            val initialIdx = if (feedItems.isNotEmpty()) feedItems.size else 0
            LazyListState(firstVisibleItemIndex = initialIdx)
        }
    }

    // Determine whether user is scrolled near the bottom (within the last item)
    val isAtBottom by remember(listState) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val totalItems = layoutInfo.totalItemsCount
            if (totalItems <= 1) true
            else {
                val lastVisibleItem = layoutInfo.visibleItemsInfo.lastOrNull()
                if (lastVisibleItem == null) false
                else {
                    lastVisibleItem.index >= totalItems - 2
                }
            }
        }
    }

    val isAtTop by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }

    var scrollDirection by remember { mutableStateOf(ScrollDirection.DOWN) }
    var showScrollButton by remember { mutableStateOf(false) }
    var shouldAutoScroll by remember(convKey) { mutableStateOf(initialSavedPos?.isNearBottom ?: true) }
    var isUserDragging by remember { mutableStateOf(false) }

    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    var isKeyboardAnimating by remember { mutableStateOf(false) }

    val focusCoordinator = ai.antigem.ui.components.LocalAppFocusCoordinator.current
    val chatInputFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }

    DisposableEffect(focusCoordinator) {
        focusCoordinator.registerScreen(
            mode = ai.antigem.AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = {
                runCatching {
                    chatInputFocusRequester.requestFocus()
                    true
                }.getOrDefault(false)
            },
            onClearFocus = {
                focusManager.clearFocus(force = true)
            }
        )
        onDispose {
            focusCoordinator.unregisterScreen(ai.antigem.AppViewMode.CHAT)
        }
    }

    val emptyScrollState = rememberScrollState()

    // Track user drag interactions so programmatic scrolling never turns off shouldAutoScroll
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    isUserDragging = false
                }
            }
        }
    }

    // Synchronized Chat & Keyboard movement:
    // When keyboard rises, scroll list / empty state up in lockstep with the rising input bar so messages and recent workspaces stay visible.
    // When keyboard hides, Compose & Android handle layout expansion natively.
    LaunchedEffect(imeInsets, density, listState, emptyScrollState) {
        var previousIme = imeInsets.getBottom(density)

        snapshotFlow { imeInsets.getBottom(density) }
            .collect { currentIme ->
                val delta = currentIme - previousIme
                if (delta > 0) {
                    isKeyboardAnimating = true
                    if (feedItems.isNotEmpty()) {
                        // Messages list: scroll up
                        listState.scrollBy(delta.toFloat())
                    } else {
                        // Empty state in new chat: scroll up so recent workspaces remain visible
                        emptyScrollState.scrollBy(delta.toFloat())
                    }
                }
                if (currentIme == 0) {
                    isKeyboardAnimating = false
                    if (feedItems.isEmpty()) {
                        emptyScrollState.scrollTo(0)
                    }
                }
                previousIme = currentIme
            }
    }

    // Decoupled asynchronous scroll observer - only user drags can change autoscroll state
    LaunchedEffect(listState) {
        var prevIdx = listState.firstVisibleItemIndex
        var prevOff = listState.firstVisibleItemScrollOffset

        snapshotFlow {
            Triple(listState.isScrollInProgress, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        }.collect { (isScrolling, currentIndex, currentOffset) ->
            if (isScrolling && !isKeyboardAnimating) {
                showScrollButton = true
                val newDir = if (currentIndex < prevIdx || (currentIndex == prevIdx && currentOffset < prevOff)) {
                    ScrollDirection.UP
                } else if (currentIndex > prevIdx || (currentIndex == prevIdx && currentOffset > prevOff)) {
                    ScrollDirection.DOWN
                } else null

                if (newDir != null && newDir != scrollDirection) {
                    scrollDirection = newDir
                }
                // ONLY disable auto-scroll if the USER is actively dragging/swiping upwards
                if (isUserDragging && newDir == ScrollDirection.UP) {
                    shouldAutoScroll = false
                }
                prevIdx = currentIndex
                prevOff = currentOffset
            }
        }
    }

    // Re-enable auto-scroll whenever the user scrolls back to the bottom
    LaunchedEffect(isAtBottom) {
        if (isAtBottom) {
            shouldAutoScroll = true
        }
    }

    // Hide scroll button after scroll stops
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress && showScrollButton) {
            delay(4000)
            showScrollButton = false
        }
    }

    DisposableEffect(convKey) {
        onDispose {
            if (convKey != "empty" && feedItems.isNotEmpty()) {
                ConversationScrollCache.save(convKey, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
            }
        }
    }



    var userSentMessageTrigger by remember { mutableStateOf(0) }

    val isDarkTheme = ai.antigem.theme.isAppInDarkTheme()

    // Background prewarm to ensure zero UI-thread lag during scroll (recent window of 12 messages)
    LaunchedEffect(messages.size, isDarkTheme) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            ChatFeedCache.prewarm(messages, windowSize = 12, isDark = isDarkTheme)
        }
    }


    // Scroll to bottom when user explicitly sends a message (instant)
    LaunchedEffect(userSentMessageTrigger) {
        if (userSentMessageTrigger > 0 && feedItems.isNotEmpty()) {
            shouldAutoScroll = true
            listState.scrollToItem(feedItems.size)
        }
    }

    // Smart auto-scroll during streaming & tool execution: follows live stream and tool calls smoothly without getting stuck
    val lastMsg = messages.lastOrNull()
    val lastToolCalls = lastMsg?.toolCalls.orEmpty()
    val isRunningOrStreaming = if (activeRunState.phase.isTerminal) {
        false
    } else {
        activeRunState.isActive || isActivelyRunning || lastMsg?.isStreaming == true
    }

    // The end of a turn is one step: the working row stays until the reply's footer (tokens, actions) exists, then
    // the two cross-fade in place while the end of the chat stays pinned (no animated scroll afterwards)
    val lastIsAssistantWithText = lastMsg?.role == ai.antigem.domain.model.MessageRole.ASSISTANT && lastMsg.content.isNotEmpty()
    val footerShown = feedItems.lastOrNull() is ChatFeedItem.AssistantFooter
    var tailFinishing by remember(convKey) { mutableStateOf(false) }
    var wasRunning by remember(convKey) { mutableStateOf(isRunningOrStreaming) }
    LaunchedEffect(convKey, isRunningOrStreaming) {
        val finished = wasRunning && !isRunningOrStreaming
        wasRunning = isRunningOrStreaming
        if (!finished) {
            tailFinishing = false
            return@LaunchedEffect
        }
        tailFinishing = true
        delay(1_000) // safety: never hold the end longer than this
        tailFinishing = false
    }
    LaunchedEffect(tailFinishing, footerShown, lastIsAssistantWithText) {
        if (tailFinishing && (footerShown || !lastIsAssistantWithText)) {
            // keep pinning for the frames in which the footer is laid out and fades in
            delay(300)
            tailFinishing = false
        }
    }
    val holdingTail = tailFinishing && lastIsAssistantWithText && !footerShown

    // Applied in the same layout pass as the new content (not a frame later), so the end of the chat (the working
    // row) never drops below the screen while the reply grows: the output grows above it
    val followTail = feedItems.isNotEmpty() && (isRunningOrStreaming || tailFinishing) && shouldAutoScroll && !isUserDragging
    if (followTail) {
        SideEffect { listState.requestScrollToItem(feedItems.size) }
    }

    // The Claude Code-style working row: under the reply for as long as the agent works, but not while it waits for
    // the user (an approval or a question)
    val waitingForUser = activeRunState.phase.needsAttention || (isClaudeChat && claudePending.isNotEmpty()) || (isOpenCodeChat && openCodePending.isNotEmpty()) || (isCodexChat && codexPending.isNotEmpty()) ||
        (isPaseoChat && paseoPermission != null) ||
        lastToolCalls.any { it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE" }
    val showWorkingRow = (isRunningOrStreaming || holdingTail) && !waitingForUser && !footerShown &&
        (!activeRunState.phase.isTerminal || activeRunState.phase == ai.antigem.domain.model.AgentRunPhase.COMPLETED)

    val rawCurrentModel = if (isAcpChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(selectedModelId, "选择模型")
    } else if (isPaseoChat) {
        val activeProvider = currentConv?.paseoProvider ?: paseoSelection.provider
        val activeModel = selectedModelId.ifBlank { paseoSelection.model.orEmpty() }
        AiModel(
            id = activeModel.ifBlank { activeProvider.orEmpty() },
            displayName = listOfNotNull(activeProvider, activeModel.takeIf(String::isNotBlank)).joinToString(" · ").ifBlank { "Paseo Agent" },
            family = ai.antigem.domain.model.ModelFamily.OTHER
        )
    } else if (isClaudeChat) {
        claudeModelList.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = when {
                claudeModelsRefreshing -> stringResource(R.string.main_ui_loading_models)
                claudeModelsError != null -> stringResource(R.string.main_ui_models_unavailable)
                else -> stringResource(R.string.main_ui_choose_model)
            },
            family = ai.antigem.domain.model.ModelFamily.CLAUDE
        )
    } else if (isOpenCodeChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = when {
                isRefreshingModels -> stringResource(R.string.main_ui_loading_models)
                openCodeModelsError != null -> stringResource(R.string.main_ui_no_models)
                selectedModelId.isNotBlank() -> selectedModelId.substringAfter('/')
                else -> stringResource(R.string.main_ui_choose_model)
            }
        )
    } else if (isCodexChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = when {
                isRefreshingModels -> stringResource(R.string.main_ui_loading_models)
                codexModelsError != null -> stringResource(R.string.main_ui_no_models)
                selectedModelId.isNotBlank() -> selectedModelId
                else -> stringResource(R.string.main_ui_choose_model)
            },
            family = ai.antigem.domain.model.ModelFamily.OTHER
        )
    } else AiModel.findInList(enabledModels, selectedModelId, preferredModelName)
    val currentModel = if (isAgyChat || isAcpChat) {
        val cleanName = rawCurrentModel.displayName
            .replace(Regex("\\s*\\((XHigh|High|Medium|Low|Med|Thinking)\\)", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleanName.isNotBlank() && cleanName != rawCurrentModel.displayName) {
            rawCurrentModel.copy(displayName = cleanName)
        } else rawCurrentModel
    } else rawCurrentModel
    val paseoChatUsage = if (isPaseoChat) {
        val usage by viewModel.paseoBackend.usage.collectAsState()
        usage[currentConv?.id]
    } else null
    var showPaseoUsage by remember(currentConv?.id) { mutableStateOf(false) }
    val paseoQuotaAgent = currentConv?.id?.takeIf { isPaseoChat && !it.startsWith("paseo-draft:") }
    var paseoQuota by remember(paseoQuotaAgent, paseoConnected, selectedModelId) {
        mutableStateOf<ai.antigem.domain.model.ModelQuota?>(null)
    }
    LaunchedEffect(paseoQuotaAgent, paseoConnected, selectedModelId, isActivelyRunning) {
        val id = paseoQuotaAgent
        if (id != null && paseoConnected && !isActivelyRunning) {
            try {
                paseoQuota = viewModel.paseoBackend.loadChatQuota(id, selectedModelId)
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                paseoQuota = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                paseoQuota = null
            }
        }
    }
    val currentQuota = if (isPaseoChat) paseoQuota else quotas.find { it.modelId == selectedModelId }

    val activeChatProject by IdeDaemonManager.activeProject.collectAsState()
    val usedProjects by IdeDaemonManager.projects.collectAsState()

    LaunchedEffect(Unit) {
        IdeDaemonManager.loadProjects(conversations)
    }

    LaunchedEffect(Unit) {
        IdeDaemonManager.serverReconnectedEvent.collect {
            IdeDaemonManager.loadProjects(conversations)
        }
    }

    var activeMarkdownDoc by remember { mutableStateOf<Pair<String, String>?>(null) }
    var activeFileDetailsPath by remember { mutableStateOf<String?>(null) }

    val conversationBackStack = rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver(
            save = { it.toList() },
            restore = { mutableStateListOf<String>().apply { addAll(it) } }
        )
    ) {
        mutableStateListOf<String>()
    }

    val navigateBackConversation: () -> Unit = {
        while (conversationBackStack.isNotEmpty()) {
            val prevId = conversationBackStack.removeAt(conversationBackStack.lastIndex)
            if (conversations.isEmpty() || conversations.any { it.id.equals(prevId, ignoreCase = true) }) {
                val currentId = currentConv?.id
                if (!currentId.isNullOrBlank() && feedItems.isNotEmpty()) {
                    ConversationScrollCache.save(currentId, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                }
                viewModel.selectConversation(prevId)
                break
            }
        }
    }

    BackHandler(enabled = showArtifactsDrawer) {
        showArtifactsDrawer = false
    }

    BackHandler(enabled = conversationBackStack.isNotEmpty() && !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open && !showArtifactsDrawer) {
        navigateBackConversation()
    }

    val currentUriHandler = androidx.compose.ui.platform.LocalUriHandler.current

    // tapped paths that are not Markdown: text opens in the IDE, anything else (video, PDF, archive…) asks which app
    val fileLinkOpener = ai.antigem.ui.files.rememberFileLinkOpener(
        onOpenedInIde = onNavigateToIde,
        onPreviewMarkdown = { mdPath ->
            scope.launch {
                val content = try {
                    val f = File(mdPath)
                    if (f.exists()) f.readText() else (IdeApiClient.readFile(mdPath) ?: "")
                } catch (e: Exception) {
                    IdeApiClient.readFile(mdPath) ?: ""
                }
                activeMarkdownDoc = mdPath to content
            }
        },
        onShowFolder = onNavigateToFiles?.let { showFiles ->
            { folder: String ->
                ai.antigem.data.files.ExplorerNav.open("screen", folder)
                showFiles()
            }
        }
    )

    val fileLinkHandler = remember(scope, conversations, currentConv?.id, listState, feedItems.size, isAtBottom) {
        FileLinkHandler(
            onOpenFile = { rawUrl ->
                try {
                    val decoded = try { java.net.URLDecoder.decode(rawUrl, "UTF-8") } catch (_: Exception) { rawUrl }
                    val cleanPath = resolveChatFileLink(decoded.removePrefix("file://").substringBefore("#"), currentConv?.workspaceUri)
                    val isMd = cleanPath.endsWith(".md", ignoreCase = true) || cleanPath.endsWith(".markdown", ignoreCase = true)
                    if (isMd) {
                        scope.launch {
                            val content = try {
                                val f = File(cleanPath)
                                if (f.exists()) f.readText() else (IdeApiClient.readFile(cleanPath) ?: "")
                            } catch (e: Exception) {
                                IdeApiClient.readFile(cleanPath) ?: ""
                            }
                            activeMarkdownDoc = cleanPath to content
                        }
                    } else {
                        fileLinkOpener.open(cleanPath)
                    }
                } catch (e: Exception) {
                    Log.e("ChatScreen", "Error opening file link $rawUrl", e)
                }
            },
            onShowDetails = { rawUrl ->
                val decoded = try { java.net.URLDecoder.decode(rawUrl, "UTF-8") } catch (_: Exception) { rawUrl }
                val cleanPath = resolveChatFileLink(decoded.removePrefix("file://").substringBefore("#"), currentConv?.workspaceUri)
                activeFileDetailsPath = cleanPath
            },
            onOpenConversation = { convId ->
                val cleanId = convId.trim()
                val target = conversations.find { it.id.equals(cleanId, ignoreCase = true) }
                if (target != null) {
                    val currentId = currentConv?.id
                    if (!currentId.isNullOrBlank() && !currentId.equals(target.id, ignoreCase = true)) {
                        if (feedItems.isNotEmpty()) {
                            ConversationScrollCache.save(currentId, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom)
                        }
                        conversationBackStack.add(currentId)
                    }
                    viewModel.selectConversation(target.id)
                    if (drawerState.isOpen) {
                        scope.launch { drawerState.close() }
                    }
                } else {
                    android.widget.Toast.makeText(context, context.getString(R.string.main_ui_this_conversation_doesn_t_exist), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    LaunchedEffect(fileLinkHandler) {
        ai.antigem.ui.components.ActiveFileLinkHandlerHolder.current = fileLinkHandler
    }

    val safeUriHandler = remember(currentUriHandler, fileLinkHandler) {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) {
                if (uri.startsWith("file://", ignoreCase = true) || uri.startsWith("/")) {
                    fileLinkHandler.onOpenFile(uri)
                } else if (uri.startsWith("conversation://", ignoreCase = true)) {
                    val convId = uri.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
                    fileLinkHandler.onOpenConversation(convId)
                } else {
                    try {
                        currentUriHandler.openUri(uri)
                    } catch (e: Exception) {
                        Log.e("ChatScreen", "Failed to open external URI: $uri", e)
                    }
                }
            }
        }
    }

    BackHandler(enabled = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open) {
        scope.launch { drawerState.close() }
    }

    val snackbarHostState = remember { SnackbarHostState() }

    val paseoDraft = currentConv?.id?.startsWith("paseo-draft:") == true
    val boundPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == currentConv?.paseoWorkspaceId }
    val conversationDirectory = currentConv?.workspaceUri.orEmpty().removePrefix("file://")
    val usesAppProject = paseoDraft && paseoConfig.mode == PaseoConnectionMode.AUTO
    val defaultPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == paseoSelection.workspaceId }

    // Create the header outside the drawer content so each lambda captures only its own dependencies.
    val chatTopBar: @Composable () -> Unit = {
        ChatTopBar(
            viewModel = viewModel,
            isInFloatingWindow = isInFloatingWindow,
            drawerState = drawerState,
            listState = listState,
            currentConv = currentConv,
            conversations = conversations,
            messages = messages,
            feedItems = feedItems,
            isPaseoChat = isPaseoChat,
            paseoDraft = paseoDraft,
            boundPaseoWorkspace = boundPaseoWorkspace,
            defaultPaseoWorkspace = defaultPaseoWorkspace,
            conversationDirectory = conversationDirectory,
            usesAppProject = usesAppProject,
            cloudProjects = cloudProjects,
            chatHeaderItems = chatHeaderItems,
            agentEntries = agentEntries,
            systemConnectionState = systemConnectionState,
            isDevModeEnabled = isDevModeEnabled,
            isLocalToolsInstalled = isLocalToolsInstalled,
            isLocalToolsEnabled = isLocalToolsEnabled,
            useSshTerminal = useSshTerminal,
            isAnyGenerationOrTaskActive = isAnyGenerationOrTaskActive,
            screenAwakeReasons = screenAwakeReasons,
            screenAwakeInfoOpen = screenAwakeInfoOpen,
            onSetScreenAwakeInfoOpen = { screenAwakeInfoOpen = it },
            isAtBottom = isAtBottom,
            conversationBackStack = conversationBackStack,
            onClearConversationBackStack = { conversationBackStack.clear() },
            openNativeTeam = openNativeTeam,
            onNavigateBackConversation = navigateBackConversation,
            onOpenFullScreen = onOpenFullScreen,
            onMinimizeWindow = onMinimizeWindow,
            onNavigateToIde = onNavigateToIde,
            onNavigateToTerminal = onNavigateToTerminal,
            onNavigateToBrowser = onNavigateToBrowser,
            onNavigateToNotes = onNavigateToNotes,
            onNavigateToFiles = onNavigateToFiles,
            onOpenProjectPicker = { showProjectPickerDialog = true },
            onOpenPaseoWorkspaceDialog = { showPaseoWorkspaceDialog = true },
            onOpenChatTelemetry = { showChatTelemetryDialog = true },
            onOpenLocalServerOutput = { showLocalServerOutputDialog = true },
            onOpenLocalToolsInstall = { showLocalToolsInstallDialog = true },
            modelLabel = ai.antigem.ui.components.shortModelName(currentModel.displayName.ifBlank { selectedModelId }),
            reasoningLabel = when {
                isCodexChat -> viewModel.codexBackend.effort.collectAsState().value
                isOpenCodeChat -> viewModel.openCodeBackend.variant.collectAsState().value.orEmpty()
                else -> thinkingPref.level.label.takeIf { thinkingPref.isEnabled }.orEmpty()
            },
            onOpenDisplayPolicy = { showDisplayPolicySheet = true },
            onOpenNativeCliTui = { showNativeCliTerminal = true },
            enabledAgents = enabledAgents,
            newChatAgent = newChatAgent,
            isFreshNewChat = isFreshNewChat,
            onPickAgent = pickAgent
        )
    }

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
        activeConversationKey = activeConversationKey,
        activeChatProject = activeChatProject,
        agyHubUrl = agyHubUrl,
        isAgyChat = isAgyChat,
        isClaudeChat = isClaudeChat,
        isOpenCodeChat = isOpenCodeChat,
        isCodexChat = isCodexChat,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        isDevModeEnabled = isDevModeEnabled,
        isServerOnline = isServerOnline,
        isNetworkConnected = isNetworkConnected,
        systemConnectionState = systemConnectionState,
        conversationError = conversationError,
        connectingAcp = isAcpChat && backendControls?.conversationId == currentConv?.id &&
            backendControls?.connection == ai.antigem.data.agent.AgentConnection.CONNECTING,
        engineStatus = when {
            isAgyChat -> agyEntry
            isClaudeChat -> claudeEntry?.takeUnless {
                claudeChatState != claudeState && !serverRestarting
            }
            isOpenCodeChat -> openCodeEntry
            isCodexChat -> codexEntry
            else -> null
        },
        paseoSubmissions = paseoSubmissions,
        effectiveSlashCommands = effectiveSlashCommands,
        slashTrigger = slashTrigger,
        mentionTrigger = mentionTrigger,
        isAtBottom = isAtBottom,
        isAtTop = isAtTop,
        showScrollButton = showScrollButton,
        showWorkingRow = showWorkingRow,
        scrollDirection = scrollDirection
    )
    val timelineCallbacks = ChatTimelineCallbacks(
        handleClaudeCommand = handleClaudeCommand,
        handleCodexCommand = handleCodexCommand,
        onOpenLocalServerOutput = { showLocalServerOutputDialog = true },
        onShowRawPayload = { showRawPayloadDialog = it },
        onPendingMessageAction = { pendingMessageAction = it },
        onRestoreCheckpoint = { restoreSheetFor = it },
        onOpenArtifactsDrawer = { showArtifactsDrawer = true },
        onSetExpandedToolRuns = { expandedToolRuns = it },
        onUserSentMessage = { userSentMessageTrigger++ },
        onHideScrollButton = { showScrollButton = false }
    )
    var showModelPopover by remember { mutableStateOf(false) }
    var composerWidthPx by remember { mutableIntStateOf(0) }
    val composerUiState = ChatComposerUiState(
        currentConv = currentConv,
        messages = messages,
        attachments = attachments,
        chatSubagents = chatSubagents,
        cloudProjects = cloudProjects,
        claudePending = claudePending,
        openCodePending = openCodePending,
        codexPending = codexPending,
        claudeStartup = claudeStartup,
        claudeChatState = claudeChatState,
        claudeState = claudeState,
        openCodeState = openCodeState,
        codexState = codexState,
        paseoConnected = paseoConnected,
        paseoPermission = paseoPermission,
        paseoProviders = paseoProviders,
        paseoSelection = paseoSelection,
        paseoChatUsage = paseoChatUsage,
        paseoTurnBehavior = paseoTurnBehavior,
        shouldFoldTools = shouldFoldTools,
        activeConversationKey = activeConversationKey,
        selectedModelId = selectedModelId,
        currentModel = currentModel,
        currentQuota = currentQuota,
        thinkingPref = thinkingPref,
        systemConnectionState = systemConnectionState,
        isAgyChat = isAgyChat,
        isClaudeChat = isClaudeChat,
        isOpenCodeChat = isOpenCodeChat,
        isCodexChat = isCodexChat,
        isPaseoChat = isPaseoChat,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        isBackgroundActive = isBackgroundActive,
        isAtBottom = isAtBottom,
        serverRestarting = serverRestarting,
        agyNotInstalled = agyNotInstalled,
        activeRunState = activeRunState,
        activeContextState = activeContextState,
        activeSessionUsage = activeSessionUsage,
        isAttachmentMenuOpen = showAttachmentSelector,
        isModelPopoverOpen = showModelPopover,
        showModelQuota = showModelQuota,
        showContextUsage = showContextUsage
    )
    val composerCallbacks = ChatComposerCallbacks(
        openClaudeSetup = openClaudeSetup,
        handleClaudeCommand = handleClaudeCommand,
        handleCodexCommand = handleCodexCommand,
        showToast = { msg, type -> showToast(msg, type) },
        onOpenClaudeLogin = { showClaudeLogin = true },
        onOpenCloudProjects = { showCloudProjects = true },
        onOpenCloudPreview = { showCloudPreview = true },
        onOpenCloudRunCommand = { showCloudRunCommand = true },
        onOpenModelSelector = { showModelSelector = true },
        onSetModelPopoverOpen = { showModelPopover = it },
        onOpenThinkingSelector = { showThinkingSelector = true },
        onOpenPaseoApprovalSelector = { showPaseoApprovalSelector = true },
        onOpenAttachmentSelector = { showAttachmentSelector = true },
        onOpenStopConfirm = { showStopConfirmDialog = true },
        onOpenPaseoUsage = { showPaseoUsage = true },
        onSetPaseoDelegateParent = { paseoDelegateParent = it },
        onSetPaseoFoldOverride = { paseoFoldOverride = it },
        onSetPaseoTurnBehavior = { paseoTurnBehavior = it },
        onSetExpandedToolRuns = { expandedToolRuns = it },
        onUserSentMessage = { userSentMessageTrigger++ },
        onOpenChatTelemetry = { showChatTelemetryDialog = true }
    )
    CompositionLocalProvider(
        LocalFileLinkHandler provides fileLinkHandler,
        androidx.compose.ui.platform.LocalUriHandler provides safeUriHandler,
        ai.antigem.ui.components.LocalSnackbarHostState provides snackbarHostState
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            ModalNavigationDrawer(
                drawerState = drawerState,
        drawerContent = {
            ChatHistoryDrawerHost(
                viewModel = viewModel,
                drawerState = drawerState,
                listState = listState,
                conversations = conversations,
                enabledAgents = enabledAgents,
                currentConv = currentConv,
                activeInstances = activeInstances,
                isConversationsLoading = isConversationsLoading,
                hasReceivedInitialSync = hasReceivedInitialSync,
                systemConnectionState = systemConnectionState,
                conversationError = conversationError,
                isActivelyRunning = isActivelyRunning,
                groupChatsByWorkspace = groupChatsByWorkspace,
                showArchivedChats = showArchivedChats,
                feedItems = feedItems,
                onOpenSettings = { showSettingsDialog = true },
                onOpenAccounts = { showAccountsDialog = true },
                onOpenProjects = { showProjectPickerDialog = true },
                onNavigateToTerminal = onNavigateToTerminal,
                onNavigateToFiles = onNavigateToFiles,
                isAtBottom = isAtBottom,
                onClearConversationBackStack = { conversationBackStack.clear() },
                onRemoveConversationFromBackStack = { id -> conversationBackStack.removeAll { it.equals(id, ignoreCase = true) } }
            )
        }
    ) {
        ai.antigem.ui.agents.BridgeVersionDialog()
        if (showDisplayPolicySheet) {
            ai.antigem.ui.components.ChatDisplayPolicySheet(
                policy = chatDisplayPolicy,
                onPolicyChange = { viewModel.updateChatDisplayPolicy(it) },
                onExpandAll = {
                    val streamingReplies = messages.filter { it.isStreaming }.mapTo(HashSet()) { it.id }
                    val raw = ChatFeedCache.buildFeedItems(messages, selectedModelId, dividers = true, modelName = modelNameOf)
                    expandedToolRuns = collectFoldableGroupKeys(raw, streamingReplies, minimum = 1)
                },
                onCollapseAll = { expandedToolRuns = emptySet() },
                onDismiss = { showDisplayPolicySheet = false }
            )
        }
        if (showNativeCliTerminal) {
            val activeAgent = currentConv?.agent ?: newChatAgent
            val detectedBinary = when (activeAgent) {
                ai.antigem.domain.model.AgentKind.OPENCODE -> viewModel.openCodeBackend.status.collectAsState().value?.binary
                ai.antigem.domain.model.AgentKind.CODEX -> viewModel.codexBackend.status.collectAsState().value?.binary
                else -> null
            }
            ai.antigem.ui.components.NativeCliTerminalDialog(
                agent = activeAgent,
                conversationId = currentConv?.id,
                workingDir = conversationDirectory.takeIf { it.isNotBlank() },
                isFrontendTurnActive = isActivelyRunning,
                onStopFrontendTurn = { viewModel.stopStreaming() },
                onDismissAndRefresh = {
                    showNativeCliTerminal = false
                    viewModel.refreshCurrentConversation()
                },
                binaryOverride = detectedBinary
            )
        }
        ChatPaseoDialogsHost(
            paseoBackend = viewModel.paseoBackend,
            currentConv = currentConv,
            isPaseoChat = isPaseoChat,
            paseoDraft = paseoDraft,
            boundPaseoWorkspace = boundPaseoWorkspace,
            conversationDirectory = conversationDirectory,
            paseoChatUsage = paseoChatUsage,
            showWorkspaceDialog = showPaseoWorkspaceDialog,
            onDismissWorkspaceDialog = { showPaseoWorkspaceDialog = false },
            showUsageDialog = showPaseoUsage,
            onDismissUsageDialog = { showPaseoUsage = false },
            delegateParentId = paseoDelegateParent,
            onDismissDelegateDialog = { paseoDelegateParent = null }
        )
        PendingAgyLoginDialogsHost(
            agyBackend = viewModel.agyBackend,
            onForwardLoginCallback = { url, cb -> viewModel.forwardLoginCallback(url, cb) }
        )
        Scaffold(
            snackbarHost = {},
            topBar = chatTopBar,
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.statusBars
        ) { paddingValues ->
            // Synchronized container that moves seamlessly with the IME keyboard
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                if (isPaseoChat) {
                    if (!conversationError.isNullOrBlank()) {
                        Text(conversationError.orEmpty(), modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                ChatTimeline(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    viewModel = viewModel,
                    listState = listState,
                    emptyScrollState = emptyScrollState,
                    inputState = inputState,
                    state = timelineUiState,
                    callbacks = timelineCallbacks
                )
                ChatComposerArea(
                    viewModel = viewModel,
                    inputState = inputState,
                    chatInputFocusRequester = chatInputFocusRequester,
                    fileLinkHandler = fileLinkHandler,
                    state = composerUiState,
                    callbacks = composerCallbacks,
                    composerWidthPx = composerWidthPx,
                    onComposerWidthChanged = { composerWidthPx = it },
                    workspacePicker = { close ->
                        ChatWorkspacePicker(
                            viewModel, currentConv, conversations, isAgyChat, isPaseoChat, cloudEnabled,
                            cloudProjects, usedProjects, close,
                            onOpenWorkspaceFolderBrowser = { showWorkspaceFolderBrowserDialog = true },
                            onOpenGitClone = { showGitCloneDialog = true },
                            onOpenCloudCreate = { showCloudCreate = true },
                            onOpenCloudProjects = { showCloudProjects = true },
                            inline = true
                        )
                    }
                )
            }
        }
    }

    // Antigravity cloud agents: projects and connections, preview, run a command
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
            userSentMessageTrigger++
        }
    )

    androidx.compose.runtime.CompositionLocalProvider(
        ai.antigem.ui.components.LocalChatComposerWidth provides
            composerWidthPx.takeIf { it > 0 }?.let { with(density) { it.toDp() } }
    ) {
        ChatModelAndThinkingSheetsHost(
            currentConv = currentConv,
            isClaudeChat = isClaudeChat,
            isCodexChat = isCodexChat,
            isOpenCodeChat = isOpenCodeChat,
            isPaseoChat = isPaseoChat,
            claudeBackend = claudeBackend,
            claudeAccount = viewModel.claudeAccount,
            codexBackend = codexBackend,
            openCodeBackend = openCodeBackend,
            paseoBackend = viewModel.paseoBackend,
            selectedModelId = selectedModelId,
            enabledModels = enabledModels,
            quotas = quotas,
            quotaSummary = quotaSummary.takeUnless { isAcpChat },
            isRefreshingModels = isRefreshingModels,
            thinkingPref = thinkingPref,
            showModelSelector = showModelSelector,
            showThinkingSelector = showThinkingSelector,
            showPaseoApprovalSelector = showPaseoApprovalSelector,
            onRefreshQuotas = { viewModel.refreshQuotas(force = true, showToastFeedback = true) },
            onSelectModel = { modelId -> viewModel.selectModel(modelId) },
            onSelectThinking = { pref -> viewModel.setThinkingPreference(pref) },
            onOpenCodexSettings = { openCodexSettings = true; showSettingsDialog = true },
            onOpenOpenCodeProviders = {
                openCodeSettingsPage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                showSettingsDialog = true
            },
            onOpenPaseoSettings = {
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.PASEO
                showSettingsDialog = true
            },
            onDismissModelSelector = { showModelSelector = false },
            onDismissThinkingSelector = { showThinkingSelector = false },
            onDismissPaseoSheets = {
                showModelSelector = false
                showThinkingSelector = false
                showPaseoApprovalSelector = false
            }
        )
    }

    // Settings Full-Screen Animated Overlay
    AnimatedVisibility(
        visible = showSettingsDialog,
        enter = slideInHorizontally(
            initialOffsetX = { it },
            animationSpec = tween(320, easing = FastOutSlowInEasing)
        ) + fadeIn(animationSpec = tween(250)),
        exit = slideOutHorizontally(
            targetOffsetX = { it },
            animationSpec = tween(280, easing = FastOutLinearInEasing)
        ) + fadeOut(animationSpec = tween(200)),
        modifier = Modifier.fillMaxSize()
    ) {
        SettingsDialog(
            authPreferences = viewModel.authPreferences,
            agyBackend = viewModel.agyBackend,
            mcpManager = viewModel.mcpManager,
            pluginsManager = viewModel.pluginsManager,
            securityManager = viewModel.securityManager,
            claude = claudeSettingsDeps,
            openCode = viewModel.openCodeBackend,
            codex = viewModel.codexBackend,
            paseo = viewModel.paseoBackend,
            agyStatus = agyEntry?.takeIf { it.agent in enabledAgents },
            enabledAgents = enabledAgents,
            isApplyingAgents = isApplyingAgents,
            onApplyAgents = { viewModel.applyAgents(it) },
            initialSection = requestedSettingsSection
                ?: if (openOpenCodeSettings) ai.antigem.ui.settings.SettingsSection.OPENCODE
                else if (openCodexSettings) ai.antigem.ui.settings.SettingsSection.CODEX else null,
            initialClaudePage = claudeSettingsPage,
            initialOpenCodePage = openCodeSettingsPage,
            initialCodexPage = codexSettingsPage,
            onInstallLocalTools = { showLocalToolsInstallDialog = true },
            onOpenLocalTerminal = onNavigateToTerminal,
            onOpenProject = { project ->
                IdeDaemonManager.setActiveProject(project)
                viewModel.onProjectChanged(project.path)
            },
            onDismiss = {
                showSettingsDialog = false
                claudeSettingsPage = null
                requestedSettingsSection = null
                openOpenCodeSettings = false
                openCodeSettingsPage = null
                openCodexSettings = false
                codexSettingsPage = null
            }
        )
    }

    ChatClaudeDialogsHost(
        claudeAccount = viewModel.claudeAccount,
        claudeBackend = claudeBackend,
        showLogin = showClaudeLogin,
        onDismissLogin = { showClaudeLogin = false },
        showUsage = showClaudeUsage,
        onDismissUsage = { showClaudeUsage = false },
        showContext = showClaudeContext,
        onDismissContext = { showClaudeContext = false }
    )

    // asked once the local environment (rootfs) is installed, before the local server starts
    // First-launch setup, one full-screen step at a time: the agents, then the terminal icon (that one waits for the
    // agent choice so the two never show at once). The steps are numbered while both are still to do.
    val agentStepPending = !hasChosenAgents &&
        (isLocalToolsInstalled || ai.antigem.data.local.LocalEnvironmentManager.isInstalled(context) || AuthPreferences.currentRemoteMode)
    val launcherStepPending = !hasSeenTerminalLauncherOnboarding && !isInFloatingWindow
    var setupSteps by remember { mutableStateOf(0) }
    LaunchedEffect(agentStepPending, launcherStepPending) {
        if (agentStepPending && launcherStepPending) setupSteps = 2
    }
    if (agentStepPending) {
        ai.antigem.ui.agents.AgentChoiceDialog(step = 1, total = if (launcherStepPending) 2 else 1) { viewModel.applyAgents(it) }
    }
    if (isApplyingAgents) {
        ai.antigem.ui.agents.AgentsApplyingDialog()
    }
    // Claude usage & context dialogs are hosted by ChatClaudeDialogsHost above.

    if (showAccountsDialog) {
        ai.antigem.ui.agents.AccountsDialog(
            agy = agyEntry?.takeIf { it.agent in enabledAgents },
            claude = claudeEntry?.takeIf { it.agent in enabledAgents },
            agyAuth = agyAuthInfo,
            claudeStatus = claudeStatus,
            onAgySignOut = { viewModel.logoutFromAgyHub() },
            onAgyCancelSignIn = { viewModel.cancelAgyLogin() },
            onAgySettings = {
                scope.launch { drawerState.close() }
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.ANTIGRAVITY
                showSettingsDialog = true
            },
            onClaudeSignOut = { viewModel.claudeAccount.logout() },
            onClaudeSettings = {
                scope.launch { drawerState.close() }
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.CLAUDE
                showSettingsDialog = true
            },
            onDismiss = { showAccountsDialog = false },
            openCode = openCodeEntry?.takeIf { it.agent in enabledAgents },
            openCodeFacts = listOfNotNull(
                openCodeStatus?.version?.let { "OpenCode $it" },
                openCodeConnected.takeIf { it.isNotEmpty() }?.let { if (it.size <= 2) it.joinToString(", ") else stringResource(R.string.main_ui_providers, it.size) },
                openCodeModelCount.takeIf { it > 0 }?.let { stringResource(R.string.main_ui_models, it) }
            ),
            onOpenCodeSettings = {
                scope.launch { drawerState.close() }
                openOpenCodeSettings = true
                showSettingsDialog = true
            },
            codex = codexEntry?.takeIf { it.agent in enabledAgents },
            codexEmail = codexAccount?.email,
            codexFacts = listOfNotNull(
                codexAccount?.plan?.replaceFirstChar { it.uppercase() }?.let { stringResource(R.string.main_ui_plan, it) },
                codexStatus?.version?.let { "Codex $it" },
                codexLimits?.primary?.let { stringResource(R.string.main_ui_of_limit_used, it.usedPercent.toInt()) }
            ),
            onCodexSignOut = { viewModel.codexBackend.logout() },
            onCodexSettings = {
                scope.launch { drawerState.close() }
                openCodexSettings = true
                showSettingsDialog = true
            }
        )
    }



    // Project checkpoints: go back to before a message (files, chat, or both), with a preview
    restoreSheetFor?.let { (msg, cp) ->
        val path = ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
        if (path == null) {
            restoreSheetFor = null
        } else {
            ai.antigem.ui.checkpoint.CheckpointRestoreSheet(
                projectPath = path,
                checkpoint = cp,
                onDismiss = { restoreSheetFor = null },
                onRestoreChat = if (isReadOnlyChat) null else {
                    {
                        viewModel.revertAndEditLastUserMessage(msg) { restoredText ->
                            inputState.setTextAndPlaceCursorAtEnd(restoredText)
                        }
                    }
                },
                agentBusy = isActivelyRunning,
                otherRunningChats = remember(path) { viewModel.runningChatsInProject(path) }
            )
        }
    }
    trackProjectAsk?.let { st ->
        ai.antigem.ui.checkpoint.TrackProjectDialog(st) { answer ->
            trackProjectAsk = null
            if (answer != null) scope.launch { ai.antigem.data.checkpoint.ProjectCheckpoints.setDecision(st.path, answer) }
        }
    }

    // Confirmation Dialog for Edit / Retry when deleting subsequent output
    pendingMessageAction?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingMessageAction = null },
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = if (action.type == MessageActionType.EDIT) stringResource(R.string.chat_screen_edit_message) else stringResource(R.string.chat_screen_regenerate_response),
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
            },
            text = {
                Column {
                    Text(
                        text = when {
                            (isClaudeChat || isOpenCodeChat || isCodexChat) && action.type == MessageActionType.EDIT ->
                                stringResource(R.string.chat_screen_this_chat_goes_back_to_right_before)
                            isClaudeChat || isOpenCodeChat || isCodexChat ->
                                stringResource(R.string.chat_screen_this_chat_goes_back_to_right_before_2, (if (isOpenCodeChat) "OpenCode" else if (isCodexChat) "Codex" else "Claude").toString())
                            action.type == MessageActionType.EDIT ->
                                stringResource(R.string.chat_screen_editing_this_message_will_delete_the_subsequent)
                            else ->
                                stringResource(R.string.chat_screen_retrying_will_delete_the_current_response_and)
                        },
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                    )
                    // files go back only through the message's restore point (Settings → Project checkpoints)
                    val cp = messageCheckpoints[action.message.id]
                    if (action.type == MessageActionType.EDIT && cp != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .padding(top = 12.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    restoreSheetFor = action.message to cp
                                    pendingMessageAction = null
                                }
                                .padding(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Icon(androidx.compose.material.icons.Icons.Outlined.History, null, tint = ai.antigem.theme.AppColors.info, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.chat_screen_put_files_back_too_use_this_message), fontSize = 13.5.sp, color = ai.antigem.theme.AppColors.info)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = action.message
                        if ((isClaudeChat || isOpenCodeChat || isCodexChat) && action.type == MessageActionType.EDIT) {
                            viewModel.editClaudeMessage(target, restoreCode = false) { restoredText ->
                                inputState.setTextAndPlaceCursorAtEnd(restoredText)
                            }
                        } else if (action.type == MessageActionType.EDIT) {
                            viewModel.revertAndEditLastUserMessage(target) { restoredText ->
                                inputState.setTextAndPlaceCursorAtEnd(restoredText)
                            }
                        } else {
                            viewModel.retryMessage(target.id)
                            userSentMessageTrigger++
                        }
                        pendingMessageAction = null
                    }
                ) {
                    Text(
                        text = when {
                            (isClaudeChat || isOpenCodeChat || isCodexChat) && action.type == MessageActionType.EDIT -> stringResource(R.string.chat_screen_edit)
                            action.type == MessageActionType.EDIT -> stringResource(R.string.chat_screen_edit_delete)
                            else -> stringResource(R.string.chat_screen_regenerate)
                        },
                        color = AppColors.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingMessageAction = null }) {
                    Text(text = stringResource(R.string.accounts_ui_cancel), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        )
    }

    // Confirmation Dialog before stopping active model generation
    ChatUtilityDialogsHost(
        viewModel = viewModel,
        currentConv = currentConv,
        conversations = conversations,
        messages = messages,
        artifacts = artifacts,
        isAgyChat = isAgyChat,
        isPaseoChat = isPaseoChat,
        hasChosenAgents = hasChosenAgents,
        cloudEnabled = cloudEnabled,
        cloudProjects = cloudProjects,
        usedProjects = usedProjects,
        currentToast = currentToast,
        onDismissToast = { currentToast = null },
        showStopConfirmDialog = showStopConfirmDialog,
        onDismissStopConfirm = { showStopConfirmDialog = false },
        showTerminalInspector = showTerminalInspector,
        onDismissTerminalInspector = { showTerminalInspector = false },
        showLocalTerminalDialog = showLocalTerminalDialog,
        onDismissLocalTerminal = { showLocalTerminalDialog = false },
        showLocalServerOutputDialog = showLocalServerOutputDialog,
        onDismissLocalServerOutput = { showLocalServerOutputDialog = false },
        showLocalToolsInstallDialog = showLocalToolsInstallDialog,
        onDismissLocalToolsInstall = { showLocalToolsInstallDialog = false },
        showRawPayloadDialog = showRawPayloadDialog,
        onDismissRawPayload = { showRawPayloadDialog = null },
        showAttachmentSelector = showAttachmentSelector,
        onDismissAttachmentSelector = { showAttachmentSelector = false },
        onOpenSkills = {
            inputState.setTextAndPlaceCursorAtEnd("/")
            runCatching { chatInputFocusRequester.requestFocus() }
        },
        onOpenMcp = { showSettingsDialog = true },
        showAttachFromFiles = showAttachFromFiles,
        onOpenAttachFromFiles = { showAttachFromFiles = true },
        onDismissAttachFromFiles = { showAttachFromFiles = false },
        showChatTelemetryDialog = showChatTelemetryDialog,
        onDismissChatTelemetry = { showChatTelemetryDialog = false },
        showProjectPickerDialog = showProjectPickerDialog,
        onDismissProjectPicker = { showProjectPickerDialog = false },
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
        fileLinkOpener = fileLinkOpener,
        onTakePhotoClick = onTakePhotoClick,
        photoPickerLauncher = photoPickerLauncher,
        filePickerLauncher = filePickerLauncher,
        snackbarHostState = snackbarHostState,
        isInFloatingWindow = isInFloatingWindow,
        agentStepPending = agentStepPending,
        launcherStepPending = launcherStepPending,
        setupSteps = setupSteps,
        onNavigateToIde = onNavigateToIde,
        onNavigateToTerminal = onNavigateToTerminal,
        onNavigateToFiles = onNavigateToFiles
    )
    } // End of Box
    } // End of CompositionLocalProvider
} // End of fun ChatScreen

@Composable
fun ChatToastBanner(
    toast: ChatToast,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = ai.antigem.ui.designsystem.dsGroupedCardColor()
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
    val iconColor = when (toast.type) {
        ChatToastType.SUCCESS -> ai.antigem.theme.AppColors.success
        ChatToastType.ERROR -> ai.antigem.theme.AppColors.danger
        ChatToastType.INFO -> MaterialTheme.colorScheme.onSurface
    }
    val icon = when (toast.type) {
        ChatToastType.SUCCESS -> Icons.Outlined.CheckCircle
        ChatToastType.ERROR -> Icons.Outlined.ErrorOutline
        ChatToastType.INFO -> Icons.Outlined.Info
    }
    val textColor = MaterialTheme.colorScheme.onSurface

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .shadow(elevation = 10.dp, shape = RoundedCornerShape(18.dp)),
        shape = RoundedCornerShape(18.dp),
        color = bgColor,
        border = BorderStroke(0.75.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = toast.message,
                color = textColor,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 18.sp,
                modifier = Modifier.weight(1f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.browser_screen_dismiss),
                    tint = textColor.copy(alpha = 0.6f),
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

enum class MessageActionType { EDIT, RETRY }
data class PendingMessageAction(val type: MessageActionType, val message: ChatMessage)

/** A `/command` being typed (no space after it yet): where its `/` is, the text after it, and whether only blanks precede it. */
internal data class SlashTrigger(val index: Int, val query: String, val nothingBefore: Boolean)

/** An `@file` mention being typed (no space after it yet): where its `@` is and the text after it. */
internal data class MentionTrigger(val index: Int, val query: String)

/**
 * A file link from a chat as a full path: a relative one ([Foo.kt](src/Foo.kt), as VS Code chats write them) is a file
 * in the chat's project folder (on the phone, or on the PC / server the bridge runs on).
 */
internal fun resolveChatFileLink(path: String, workspaceUri: String?): String {
    if (path.startsWith("/") || path.isBlank()) return path
    val base = workspaceUri?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return path
    val parts = ArrayDeque(base.split('/').filter { it.isNotEmpty() })
    for (seg in path.split('/')) {
        when (seg) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeLast()
            else -> parts.addLast(seg)
        }
    }
    return "/" + parts.joinToString("/")
}

