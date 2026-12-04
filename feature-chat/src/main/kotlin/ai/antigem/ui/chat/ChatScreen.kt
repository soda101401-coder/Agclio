package ai.antigem.ui.chat

import ai.antigem.data.preferences.ChatDisplayPrefs
import ai.antigem.ui.components.LocalChatVisualStyle
import ai.antigem.ui.components.LocalChatDisplayMode
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.dsTopEdgeMaterial
import androidx.compose.ui.layout.onSizeChanged

import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.ui.settings.SettingsDialog
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.components.LocalFileLinkHandler
import ai.antigem.ui.components.ToolCallExpansionCache
import ai.antigem.ui.components.CodeBlockExpansionCache
import android.app.Activity
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsConfirmDialog

enum class ScrollDirection { UP, DOWN }

/** ACP/SIWC and Paseo own their controls; a new native chat defaults to AGY. */
internal fun nativeChatAgent(agent: AgentKind?, acp: Boolean, paseo: Boolean): AgentKind? =
    if (acp || paseo) null else agent ?: AgentKind.AGY



/** Classify the focused conversation once, outside the large composable's flow analysis. */
private class ChatAgentMode(conversation: ai.antigem.domain.model.Conversation?, controlsConversationId: String?) {
    val isPaseo = conversation?.paseo == true
    val isSiwc = conversation?.siwcAccountId != null
    val isAcp = isSiwc || conversation?.acpProvider != null ||
        (controlsConversationId != null && controlsConversationId == conversation?.id)
    private val nativeAgent = nativeChatAgent(conversation?.agent, isAcp, isPaseo)
    val isClaude = nativeAgent == AgentKind.CLAUDE
    val isOpenCode = nativeAgent == AgentKind.OPENCODE
    val isCodex = nativeAgent == AgentKind.CODEX
    val isAgy = nativeAgent == AgentKind.AGY
}

/** Owns the tail's effects and transient working-row visibility independently of the screen. */
@Composable
private fun rememberChatTailWorkingRow(
    convKey: String,
    messages: List<ChatMessage>,
    activeRunState: ai.antigem.domain.model.AgentRunSnapshot,
    isActivelyRunning: Boolean,
    feedItems: List<ChatFeedItem>,
    shouldAutoScroll: Boolean,
    isUserDragging: Boolean,
    listState: LazyListState,
    pendingNativeInteraction: Boolean,
): Boolean {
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
    val waitingForUser = activeRunState.phase.needsAttention || pendingNativeInteraction ||
        lastToolCalls.any { it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE" }
    return (isRunningOrStreaming || holdingTail) && !waitingForUser && !footerShown &&
        (!activeRunState.phase.isTerminal || activeRunState.phase == ai.antigem.domain.model.AgentRunPhase.COMPLETED)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = viewModel(),
    onNavigateToIde: () -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToFiles: (() -> Unit)? = null,
    isVisible: Boolean = true
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    LaunchedEffect(isVisible) {
        if (!isVisible) drawerState.snapTo(DrawerValue.Closed)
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
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    // a Claude Code subagent's transcript: it can only be read
    val isReadOnlyChat = currentConv?.readOnly == true
    // subagents of the chat on screen (and theirs), newest first: the agents chip of the Claude strip
    val subagentRoot = currentConv?.takeIf {
        !it.paseo && it.acpProvider == null && it.siwcAccountId == null &&
            (it.agent == ai.antigem.domain.model.AgentKind.CLAUDE || it.agent == ai.antigem.domain.model.AgentKind.OPENCODE)
    }?.id
    val chatSubagents = if (subagentRoot == null) emptyList() else remember(conversations, subagentRoot) {
        val root = subagentRoot
        run {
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
    val newChatAgent by viewModel.newChatAgent.collectAsStateWithLifecycle()
    val backendControls by viewModel.activeControls.collectAsStateWithLifecycle()
    val mode = ChatAgentMode(currentConv, backendControls?.conversationId)
    val isPaseoChat = mode.isPaseo
    val isSiwcChat = mode.isSiwc
    val isAcpChat = mode.isAcp
    val isClaudeChat = mode.isClaude
    val isOpenCodeChat = mode.isOpenCode
    val isCodexChat = mode.isCodex
    val isAgyChat = mode.isAgy
    val openCodeBackend = viewModel.openCodeBackend
    val openCodePending = if (isOpenCodeChat) openCodeBackend.pendingPermissions.collectAsStateWithLifecycle().value else emptyList()
    val openCodeState by openCodeBackend.state.collectAsStateWithLifecycle()
    val openCodeStatus by openCodeBackend.status.collectAsStateWithLifecycle()
    val openCodeModelsError by openCodeBackend.chatModelsError.collectAsStateWithLifecycle()
    var openOpenCodeSettings by remember { mutableStateOf(false) }
    // the OpenCode page Settings opens on (OpenCode CLI for the Install button, Providers from the model picker)
    var openCodeSettingsPage by remember { mutableStateOf<ai.antigem.ui.opencode.OpenCodeSettingsPage?>(null) }
    LaunchedEffect(Unit) {
        openCodeBackend.toasts.collect {
            ai.antigem.ui.components.AppToastHelper.showToast(it, ai.antigem.ui.components.ChatToastType.INFO)
        }
    }
    val codexBackend = viewModel.codexBackend
    val codexPending = if (isCodexChat) codexBackend.pendingApprovals.collectAsStateWithLifecycle().value else emptyList()
    val codexState by codexBackend.state.collectAsStateWithLifecycle()
    val codexStatus by codexBackend.status.collectAsStateWithLifecycle()
    val codexAccount by codexBackend.account.collectAsStateWithLifecycle()
    val codexModelsError by codexBackend.modelsError.collectAsStateWithLifecycle()
    val codexLimits by codexBackend.rateLimits.collectAsStateWithLifecycle()
    val focusedCodexAccount by codexBackend.focusedNativeAccount.collectAsStateWithLifecycle()
    val codexRuntimeSelection by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val codexOwner = currentConv?.id?.takeIf { isCodexChat }?.let(codexBackend::nativeRuntimeId)
    val scopedCodex = if (codexOwner == codexRuntimeSelection.id)
        ai.antigem.data.agent.codex.CodexChatBackend.NativeThreadAccount(codexState, codexAccount, codexLimits)
    else focusedCodexAccount?.takeIf { it.first == currentConv?.id }?.second
    val scopedCodexState = scopedCodex?.state
    LaunchedEffect(currentConv?.id, isCodexChat, isOpenCodeChat, codexRuntimeSelection.id) {
        if (isCodexChat) codexBackend.refreshModels()
        if (isOpenCodeChat) openCodeBackend.refreshChatModels()
    }
    var scopedOpenCodeState by remember(currentConv?.id) {
        mutableStateOf<ai.antigem.data.agent.opencode.OpenCodeState?>(null)
    }
    LaunchedEffect(isVisible, currentConv?.id, isCodexChat, isOpenCodeChat, lifecycleOwner, codexRuntimeSelection.id) {
        if (!isVisible) return@LaunchedEffect
        val id = currentConv?.id ?: return@LaunchedEffect
        if (!isCodexChat && !isOpenCodeChat) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Native binding transitions are already published by the runtime.
            // Account/health reads remain a recovery fallback, only on screen.
            if (isCodexChat) launch {
                ai.antigem.data.local.RustCodexRuntime.bindingRevision.collectLatest {
                    while (true) {
                        if (codexBackend.nativeRuntimeId(id)?.let { it != codexRuntimeSelection.id } == true)
                            codexBackend.refreshFocusedNativeAccount(id)
                        delay(30_000)
                    }
                }
            }
            if (isOpenCodeChat) launch {
                ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision.collectLatest {
                    while (true) {
                        scopedOpenCodeState = if (openCodeBackend.nativeRuntimeId(id) == codexRuntimeSelection.id)
                            null else openCodeBackend.nativeSessionState(id)
                        delay(30_000)
                    }
                }
            }
        }
    }
    var openCodexSettings by remember { mutableStateOf(false) }
    // the Codex page Settings opens on (Account & CLI for the Install button and Sign in, MCP for /mcp)
    var codexSettingsPage by remember { mutableStateOf<ai.antigem.ui.codex.CodexSettingsPage?>(null) }
    LaunchedEffect(Unit) {
        codexBackend.toasts.collect {
            ai.antigem.ui.components.AppToastHelper.showToast(it, ai.antigem.ui.components.ChatToastType.INFO)
        }
    }
    val pickAgent: (ai.antigem.domain.model.AgentKind) -> Unit = { agent -> viewModel.setNewChatAgent(agent) }
    val claudeBackend = viewModel.claudeBackend
    val claudePending = if (isClaudeChat) claudeBackend.pendingPermissions.collectAsStateWithLifecycle().value else emptyList()
    val claudeStatus by viewModel.claudeAccount.status.collectAsStateWithLifecycle()
    val claudeSlashCommands = if (isClaudeChat) claudeBackend.slashCommands.collectAsStateWithLifecycle().value else emptyList()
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
                ai.antigem.domain.model.ChatMessage(
                    id = pending.id, conversationId = pending.conversationId,
                    role = ai.antigem.domain.model.MessageRole.USER, content = pending.text,
                    createdAt = pending.createdAt, attachments = pending.attachments
                )
            }
        }
    }
    val artifacts by viewModel.artifacts.collectAsStateWithLifecycle()
    val providerSelectedModelId by viewModel.selectedModelId.collectAsStateWithLifecycle()
    val selectedModelId = if (isPaseoChat) currentConv?.modelId.orEmpty() else providerSelectedModelId
    val availableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val enabledModels by viewModel.enabledModels.collectAsStateWithLifecycle()
    val isRefreshingModels by viewModel.isRefreshingModels.collectAsStateWithLifecycle()
    val quotas by viewModel.quotas.collectAsStateWithLifecycle()
    val isDevModeEnabled by viewModel.isDevModeEnabled.collectAsStateWithLifecycle()
    val isServerOnline by viewModel.isServerOnline.collectAsStateWithLifecycle()
    val conversationError by viewModel.conversationError.collectAsStateWithLifecycle()
    val activeInstances by viewModel.activeInstances.collectAsStateWithLifecycle()
    val isActivelyRunning by viewModel.isCurrentChatActivelyRunning.collectAsStateWithLifecycle()
    val isBackgroundActive by viewModel.isCurrentChatBackgroundActive.collectAsStateWithLifecycle()
    val quotaSummary = if (isAgyChat) viewModel.quotaSummary.collectAsStateWithLifecycle().value else null
    val preferredModelName = if (isAgyChat) viewModel.preferredModelName.collectAsStateWithLifecycle().value else viewModel.preferredModelName.value
    val isLocalToolsEnabled by viewModel.isLocalToolsEnabled.collectAsStateWithLifecycle(initialValue = false)
    val isLocalToolsInstalled by viewModel.isLocalToolsInstalled.collectAsStateWithLifecycle(initialValue = false)
    val useSshTerminal by viewModel.useSshTerminal.collectAsStateWithLifecycle(initialValue = false)
    // the floating theme picker opened from the sidebar's palette button
    var showExitFromSettings by remember { mutableStateOf(false) }
    val agyHubUrl by viewModel.agyHubUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val groupChatsByWorkspace by viewModel.groupChatsByWorkspace.collectAsStateWithLifecycle()
    val showModelQuota by viewModel.authPreferences.showModelQuota.collectAsStateWithLifecycle(initialValue = true)
    val showContextUsage by viewModel.authPreferences.showContextUsage.collectAsStateWithLifecycle(initialValue = true)
    val contextNavStyle by ai.antigem.data.preferences.ChatNavStylePrefs.style.collectAsStateWithLifecycle()
    val contextPosition by ai.antigem.data.preferences.ChatNavStylePrefs.contextPosition.collectAsStateWithLifecycle()
    val capsuleLongPress by ai.antigem.data.preferences.ChatNavStylePrefs.longPressAction.collectAsStateWithLifecycle()
    val showTopContext = showContextUsage && contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE && contextNavStyle == ai.antigem.data.preferences.ChatNavStyle.COLLAPSIBLE_CAPSULE_BOTTOM_WORKSPACE
    val showArchivedChats by viewModel.showArchivedChats.collectAsStateWithLifecycle()
    val hasSeenTerminalLauncherOnboarding by viewModel.authPreferences.hasSeenTerminalLauncherOnboarding.collectAsStateWithLifecycle(initialValue = true)
    val systemConnectionState by viewModel.systemConnectionState.collectAsStateWithLifecycle()
    val isNetworkConnected by viewModel.isNetworkConnectedState.collectAsStateWithLifecycle()
    val isAnyGenerationOrTaskActive by viewModel.isAnyGenerationOrTaskActive.collectAsStateWithLifecycle()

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

    val drawerKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) {
            focusManager.clearFocus(force = true)
            drawerKeyboard?.hide()
        }
    }
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            viewModel.onDrawerOpened()
        }
    }

    var showModelSelector by remember { mutableStateOf(false) }
    var paseoTurnBehavior by remember(currentConv?.id) { mutableStateOf("steer") }
    var showLocalTerminalDialog by rememberSaveable { mutableStateOf(false) }
    var showPaseoWorkspaceDialog by rememberSaveable { mutableStateOf(false) }
    var paseoDelegateParent by remember { mutableStateOf<String?>(null) }
    val paseoPermission = if (isPaseoChat) {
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
    val paseoWorkspaces by viewModel.paseoBackend.workspaces.collectAsStateWithLifecycle()
    val paseoProviders by viewModel.paseoBackend.providers.collectAsStateWithLifecycle()
    val paseoConfig by viewModel.paseoBackend.connectionConfig.collectAsStateWithLifecycle()
    val paseoSelection = paseoConfig.selection
    val paseoConnected by viewModel.paseoBackend.connected.collectAsStateWithLifecycle()
    var showLocalToolsInstallDialog by remember { mutableStateOf(false) }
    var showLocalServerOutputDialog by remember { mutableStateOf(false) }
    val serverStatus by ai.antigem.data.local.LocalServerManager.status.collectAsStateWithLifecycle()
    var showRawPayloadDialog by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var showSessionStats by remember(currentConv?.id, newChatAgent) { mutableStateOf(false) }
    LaunchedEffect(showSessionStats, currentConv?.id) {
        if (showSessionStats && currentConv?.agent == ai.antigem.domain.model.AgentKind.CLAUDE &&
            currentConv?.paseo != true && currentConv?.acpProvider == null) {
            viewModel.claudeBackend.refreshContextUsage()
        }
    }
    var showNativeCliTerminal by remember { mutableStateOf(false) }
    var nativeChildrenConversation by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var nativeLiveChildId by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var showCodexGoal by remember(currentConv?.id) { mutableStateOf(false) }
    var showCodexBackgroundTerminals by remember(currentConv?.id) { mutableStateOf(false) }
    val activeRunState by viewModel.activeRunState.collectAsStateWithLifecycle()
    val activeContextState by viewModel.activeContextState.collectAsStateWithLifecycle()
    val activeSessionUsage by viewModel.activeSessionUsage.collectAsStateWithLifecycle()
    val activeReportedUsage by viewModel.activeReportedUsage.collectAsStateWithLifecycle()
    val chatDisplayPolicy by viewModel.chatDisplayPolicy.collectAsStateWithLifecycle()
    var showSettingsDialog by remember { mutableStateOf(false) }
    var skipSettingsExit by remember { mutableStateOf(false) }
    LaunchedEffect(showSettingsDialog) {
        if (showSettingsDialog) skipSettingsExit = false
    }
    var showSiwcAccount by remember { mutableStateOf(false) }
    var showSiwcOptions by remember { mutableStateOf(false) }
    val siwcChat by viewModel.siwcProvider.active.collectAsStateWithLifecycle()
    val pickSiwc: () -> Unit = {
        scope.launch {
            try {
                val account = viewModel.siwcProvider.selectedAccount()
                if (isSiwcChat) {
                    if (siwcChat?.currentConversation?.value?.id == currentConv?.id) showSiwcOptions = true
                    else showSiwcAccount = true
                } else if (account == null) showSiwcAccount = true
                else viewModel.openSiwcChat(account.id, fresh = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { showSiwcAccount = true }
        }
    }
    // an error card's "Reconnect in Settings" (an OpenCode account the provider rejected)
    LaunchedEffect(Unit) {
        ai.antigem.ui.opencode.OpenCodeUiEvents.openProviders.collect {
            openCodeSettingsPage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
            showSettingsDialog = true
        }
    }
    var showAttachmentSelector by remember(currentConv?.id) { mutableStateOf(false) }
    var attachmentAnchor by remember { mutableStateOf<androidx.compose.ui.unit.IntRect?>(null) }
    var showAttachFromFiles by remember(currentConv?.id) { mutableStateOf(false) }
    var showProjectPickerDialog by remember { mutableStateOf(false) }
    var showGitCloneDialog by remember { mutableStateOf(false) }
    var showWorkspaceFolderBrowserDialog by remember { mutableStateOf(false) }
    var showStopConfirmDialog by remember(currentConv?.id) { mutableStateOf(false) }
    var isInitialGracePeriod by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(3500)
        isInitialGracePeriod = false
    }

    var requestedSettingsSection by remember { mutableStateOf<ai.antigem.ui.settings.SettingsSection?>(null) }
    var requestedAgySettingsProtocol by remember { mutableStateOf<Boolean?>(null) }
    var requestedAgyConfigRuntimeId by remember { mutableStateOf<String?>(null) }
    var requestedAgyConfigWorkspace by remember { mutableStateOf<String?>(null) }
    var codexMcpThreadId by remember { mutableStateOf<String?>(null) }
    var claudeMcpConversation by remember { mutableStateOf<ai.antigem.domain.model.Conversation?>(null) }
    var openCodeMcpConversation by remember { mutableStateOf<ai.antigem.domain.model.Conversation?>(null) }

    // Antigravity cloud agents (Remote Agents): cloud projects, through the hub
    LaunchedEffect(Unit) { ai.antigem.data.agent.agy.AgyCloud.init(context) }
    val cloudProjects by ai.antigem.data.agent.agy.AgyCloud.projects.collectAsStateWithLifecycle()
    // off by default (Settings → Antigravity → Cloud agents): then nothing cloud is asked for or shown
    val cloudEnabled by ai.antigem.data.agent.agy.AgyCloud.enabled.collectAsStateWithLifecycle()
    LaunchedEffect(systemConnectionState.canSend, cloudEnabled) {
        if (systemConnectionState.canSend && cloudEnabled) ai.antigem.data.agent.agy.AgyCloud.refreshProjects()
    }
    var showCloudProjects by remember { mutableStateOf(false) }
    var showCloudCreate by remember { mutableStateOf(false) }
    var showCloudPreview by remember { mutableStateOf(false) }
    /** The in-app preview on screen: (cloud chat, port). */
    var cloudPreviewInApp by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var showCloudRunCommand by remember { mutableStateOf(false) }

    fun showToast(message: String, type: ChatToastType? = null) =
        AppToastHelper.showToast(message, type)

    val agyAuthInfo by viewModel.agyAuthInfo.collectAsStateWithLifecycle()
    val isAuthBusy by viewModel.isAuthBusy.collectAsStateWithLifecycle()

    // Per-agent health for the status dot, accounts, new-chat picker and empty chat (only enabled agents)
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    val hasChosenAgents by viewModel.hasChosenAgents.collectAsStateWithLifecycle()
    val isApplyingAgents by viewModel.isApplyingAgents.collectAsStateWithLifecycle()
    val claudeStartup by claudeBackend.startupStatus.collectAsStateWithLifecycle()
    val claudeModelsError by claudeBackend.modelsError.collectAsStateWithLifecycle()
    var showClaudeUsage by remember { mutableStateOf(false) }
    val claudeState by viewModel.claudeAccount.state.collectAsStateWithLifecycle()
    val claudeNativeAccount by viewModel.claudeAccount.sessionAccount.collectAsStateWithLifecycle()
    val claudeSessionOwner = currentConv?.id?.takeIf { isClaudeChat }?.let(claudeBackend::nativeRuntimeId)
    val claudeBound = isClaudeChat && currentConv?.id?.let(claudeBackend::requiresNativeAccount) == true
    val claudeSessionAccount = claudeNativeAccount?.takeIf { it.sessionId == currentConv?.id && it.runtimeId == claudeSessionOwner }
    val claudeOwnerState = if (claudeBound) claudeSessionAccount?.state
        ?: if (claudeSessionOwner == null) ai.antigem.data.agent.claude.ClaudeStatus.ERROR else ai.antigem.data.agent.claude.ClaudeStatus.CHECKING
        else claudeState
    // a chat on a custom provider's model needs no Claude login: it can send (and shows no sign-in prompt) signed out
    val claudeChatState = if (
        ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(selectedModelId).isNotEmpty() &&
        (claudeOwnerState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT || claudeOwnerState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNING_IN)
    ) ai.antigem.data.agent.claude.ClaudeStatus.READY else claudeOwnerState
    val claudeStatusError by viewModel.claudeAccount.statusError.collectAsStateWithLifecycle()
    // a reply failed because the Claude sign-in expired while the app stayed open: once the re-check confirms the
    // sign-out, show the sign-in (as after a fresh start) instead of only the error; custom-provider chats need no login
    val claudeNeedsLogin by claudeBackend.needsLogin.collectAsStateWithLifecycle()
    val claudeForeignRuntime = claudeBound && claudeSessionOwner != codexRuntimeSelection.id
    val openClaudeChatLogin = {
        if (claudeForeignRuntime) ai.antigem.ui.components.AppToastHelper.showToast(
            "请在此会话所属运行环境的 Claude 账户设置中登录：${claudeSessionOwner ?: "未知环境"}",
            ai.antigem.ui.components.ChatToastType.INFO)
        else showClaudeLogin = true
    }
    LaunchedEffect(claudeNeedsLogin, claudeChatState, claudeForeignRuntime) {
        if (claudeNeedsLogin && isClaudeChat && claudeChatState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT) openClaudeChatLogin()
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
    val agyCliInfo by ai.antigem.data.remote.BridgeInfo.agyCli.collectAsStateWithLifecycle()
    val agyNotInstalled = ai.antigem.ui.agents.agyNotInstalled(systemConnectionState, agyCliInfo)
    // installs right away; Settings → Antigravity → Account & CLI shows the progress (the hub starts when it is done)
    val installAgy = {
        ai.antigem.data.remote.BridgeInfo.installAgy()
        requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.AGY_CLI
        showSettingsDialog = true
    }
    val selectedAgyAcpMode = !AuthPreferences.currentRemoteMode &&
        ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(ai.antigem.domain.model.AgentKind.AGY) == "acp"
    val agyAcpMode = !AuthPreferences.currentRemoteMode &&
        (currentConv?.acpProvider == "agy" || selectedAgyAcpMode)
    val agyAcpRuntime = codexRuntimeSelection
    val rustHostStatus by ai.antigem.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val nativeCodex = ai.antigem.data.local.RustCodexRuntime.managesLocal(context)
    val nativeOpenCode = ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(context)
    val rustRestarting = rustHostStatus is ai.antigem.data.local.LocalServerStatus.Starting ||
        rustHostStatus is ai.antigem.data.local.LocalServerStatus.Stopping
    val currentRestarting = when {
        isAcpChat -> false
        isCodexChat && nativeCodex -> rustRestarting
        isOpenCodeChat && nativeOpenCode -> rustRestarting
        else -> serverRestarting
    }
    val observedAgyAcpAccount by viewModel.acpBackend.agyAcpAccount.collectAsStateWithLifecycle()
    val focusedAgyAcpAccount by viewModel.focusedAgyAcpAccount.collectAsStateWithLifecycle()
    val isAgyAcpChat = currentConv?.acpProvider == "agy"
    val agyAcpSessionAccount = focusedAgyAcpAccount?.takeIf { isAgyAcpChat && it.first == currentConv?.id }
    val agyAcpSessionRuntimeId = agyAcpSessionAccount?.second
    val agyAcpAccount = if (isAgyAcpChat) {
        agyAcpSessionAccount?.third
            ?: observedAgyAcpAccount?.takeIf { it.runtimeId == agyAcpSessionRuntimeId }
    } else observedAgyAcpAccount?.takeIf { it.runtimeId == agyAcpRuntime.id }
    LaunchedEffect(currentConv?.id, agyAcpSessionRuntimeId, agyAcpAccount?.email) {
        nativeChildrenConversation = null
        nativeLiveChildId = null
    }
    val shouldPrepareAgyAcp = agyAcpMode && (isAgyAcpChat || ai.antigem.domain.model.AgentKind.AGY in enabledAgents)
    LaunchedEffect(shouldPrepareAgyAcp, agyAcpRuntime.id, agyAcpRuntime.isInstalled,
        currentConv?.id, observedAgyAcpAccount?.state) {
        if (!shouldPrepareAgyAcp) return@LaunchedEffect
        val selection = currentConv?.takeIf {
            isAgyAcpChat && agyAcpSessionRuntimeId == agyAcpRuntime.id
        }?.workingDirectory.orEmpty()
        viewModel.acpBackend.prepareAgyConnection(selection)
        // A draft needs only the transport. Restore an existing native session
        // after login, but do not create a session just to verify credentials.
        if (isAgyAcpChat && currentConv?.sessionId?.isNotBlank() == true &&
            observedAgyAcpAccount?.state == "authenticated" &&
            observedAgyAcpAccount?.runtimeId == agyAcpSessionRuntimeId) {
            currentConv?.id?.let(viewModel.acpBackend::ensureConnected)
        }
    }
    val agyHubEntry = if (isAgyChat || ai.antigem.domain.model.AgentKind.AGY in enabledAgents) {
        ai.antigem.ui.agents.agyStatusEntry(
            state = systemConnectionState,
            authInfo = agyAuthInfo,
            isAuthBusy = isAuthBusy,
            inStartupGrace = isInitialGracePeriod,
            serverRestarting = serverRestarting,
            onSignIn = { viewModel.loginToAgyHub() },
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
    val agyEntry = if (isAgyChat || ai.antigem.domain.model.AgentKind.AGY in enabledAgents) {
        if (agyAcpMode && !(isAgyChat && currentConv?.sessionId?.isNotBlank() == true)) {
            val ready = agyAcpAccount?.verifiedSession == true || agyAcpAccount?.state == "authenticated"
            val signedOut = agyAcpAccount?.state == "unauthenticated"
            ai.antigem.ui.agents.AgentStatusEntry(
                agent = ai.antigem.domain.model.AgentKind.AGY,
                label = if (ready) "ACP 已登录" else if (signedOut) "需要登录" else "ACP 待验证",
                color = if (ready) ai.antigem.theme.AppColors.success else androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                detail = agyAcpAccount?.email ?: "官方 AGY ACP",
                action = ai.antigem.ui.agents.AgentStatusAction("AGY 账号") {
                    requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.AGY_CLI
                    showSettingsDialog = true
                },
                isReady = ready, isSignedOut = signedOut,
            )
        } else agyHubEntry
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
    val claudeSessionEntry = if (claudeBound) ai.antigem.ui.agents.claudeStatusEntry(
        state = claudeChatState, status = claudeSessionAccount?.status,
        error = claudeSessionAccount?.error ?: if (claudeSessionOwner == null) "会话所属运行环境无法确认" else null,
        serverRestarting = false,
        onSignIn = openClaudeChatLogin, onSetup = openClaudeChatLogin,
        onRestartServer = { viewModel.refreshClaudeChatAccount() }, onRetry = { viewModel.refreshClaudeChatAccount() }
    ) else claudeEntry
    val openCodeEntry = if (isOpenCodeChat || ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents) {
        ai.antigem.ui.agents.openCodeStatusEntry(
            state = if (isOpenCodeChat) scopedOpenCodeState ?: openCodeState else openCodeState,
            status = openCodeStatus,
            serverRestarting = if (nativeOpenCode) rustRestarting else serverRestarting,
            // installs right away; Settings → OpenCode shows the progress
            onSetup = {
                viewModel.openCodeBackend.startCliJob("install")
                openCodeSettingsPage = ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER
                showSettingsDialog = true
            },
            onRestartServer = {
                if (nativeOpenCode) viewModel.openCodeBackend.restartServer { error ->
                    error?.let { ai.antigem.ui.components.AppToastHelper.showToast(it, ai.antigem.ui.components.ChatToastType.INFO) }
                } else restartLocalServer()
            },
            onRetry = { viewModel.openCodeBackend.retryConnections() }
        )
    } else null
    val codexEntry = if (isCodexChat || ai.antigem.domain.model.AgentKind.CODEX in enabledAgents) {
        ai.antigem.ui.agents.codexStatusEntry(
            state = codexState,
            status = codexStatus,
            account = codexAccount,
            serverRestarting = if (nativeCodex) rustRestarting else serverRestarting,
            // installs right away; Settings → Codex shows the progress
            onSetup = {
                codexBackend.startCliJob("install")
                codexSettingsPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                showSettingsDialog = true
            },
            // Account page owns the login method and authorization state.
            onSignIn = {
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE
                codexSettingsPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                showSettingsDialog = true
            },
            onRestartServer = {
                if (nativeCodex) codexBackend.restartServer { error ->
                    error?.let { ai.antigem.ui.components.AppToastHelper.showToast(it, ai.antigem.ui.components.ChatToastType.INFO) }
                } else restartLocalServer()
            },
            onRetry = { codexBackend.retryConnections() }
        )
    } else null
    val codexSessionEntry = if (isCodexChat && currentConv?.id?.let(codexBackend::nativeRuntimeId) != null) {
        val snapshot = scopedCodex
        val state = snapshot?.state ?: ai.antigem.data.agent.codex.CodexState.CHECKING
        ai.antigem.ui.agents.AgentStatusEntry(
            agent = ai.antigem.domain.model.AgentKind.CODEX,
            label = state.label,
            color = if (state == ai.antigem.data.agent.codex.CodexState.READY) ai.antigem.theme.AppColors.success
                else androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            detail = listOfNotNull(snapshot?.account?.email, snapshot?.account?.plan).joinToString(" · ").ifBlank { null },
            pending = state == ai.antigem.data.agent.codex.CodexState.CHECKING,
            isReady = state == ai.antigem.data.agent.codex.CodexState.READY,
            isSignedOut = state == ai.antigem.data.agent.codex.CodexState.SIGNED_OUT
        )
    } else codexEntry
    val agentEntries = listOfNotNull(agyEntry, claudeEntry, openCodeEntry, codexSessionEntry)
        .filter { it.agent in enabledAgents }

    // Codex's "/" commands that open a screen of the app instead of going to Codex
    val handleCodexCommand: (ai.antigem.data.agent.codex.CodexChatBackend.AppCommand) -> Unit = { cmd ->
        when (cmd) {
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MODEL_PICKER -> showModelSelector = true
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.GOAL -> showCodexGoal = true
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.SUBAGENTS -> {
                nativeLiveChildId = null
                nativeChildrenConversation = currentConv?.id
            }
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.BACKGROUND_TERMINALS -> showCodexBackgroundTerminals = true
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.SETTINGS -> { openCodexSettings = true; showSettingsDialog = true }
            ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MCP -> {
                codexMcpThreadId = currentConv?.id?.takeIf { isCodexChat && !it.startsWith("codex-new-") && currentConv?.isCloud != true }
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
            ai.antigem.data.agent.claude.ClaudeAppCommand.Context -> showSessionStats = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.ModelPicker -> showModelSelector = true
            ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp -> {
                claudeMcpConversation = currentConv?.takeIf { isClaudeChat }
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.MCP
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Settings -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.DEFAULTS
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Permissions -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.PERMISSIONS
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Plugins -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.PLUGINS
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Skills -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.SKILLS
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Memory -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.MEMORY
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.Account -> {
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT
                showSettingsDialog = true
            }
            ai.antigem.data.agent.claude.ClaudeAppCommand.NewChat -> viewModel.startNewChat(ai.antigem.domain.model.AgentKind.CLAUDE)
            is ai.antigem.data.agent.claude.ClaudeAppCommand.Done ->
                ai.antigem.ui.components.AppToastHelper.showToast(cmd.message, ai.antigem.ui.components.ChatToastType.INFO)
        }
    }
    var showAccountsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.authFeedbackMessage.collect { msg -> showToast(msg) }
        }
    }

    val attachments by viewModel.attachments.collectAsStateWithLifecycle()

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
    val runHandoff by ai.antigem.data.run.RunPanel.chatHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(runHandoff) {
        val text = runHandoff ?: return@LaunchedEffect
        val current = inputState.text.toString()
        inputState.setTextAndPlaceCursorAtEnd(if (current.isBlank()) text else current.trimEnd() + "\n\n" + text)
        ai.antigem.data.run.RunPanel.chatHandoff.value = null
    }
    // The `/` and `@` popups depend only on the command / mention being typed, so ordinary typing doesn't redraw this screen
    val slashTrigger by remember {
        derivedStateOf { findSlashTrigger(inputState.text) }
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
    var visibleRunSnapshot by remember(currentConv?.id) { mutableStateOf<ai.antigem.domain.model.AgentRunSnapshot?>(null) }
    var statusInWorkspace by remember(currentConv?.id) { mutableStateOf(false) }
    var dockedQuestionId by remember(currentConv?.id) { mutableStateOf<String?>(null) }
    var floatingStatusHeight by remember { mutableIntStateOf(0) }
    var pendingMessageAction by remember(currentConv?.id) { mutableStateOf<PendingMessageAction?>(null) }
    // Project checkpoints: the open chat's restore points, the "go back" sheet, and the one-time "track this project?"
    val messageCheckpoints by viewModel.messageCheckpoints.collectAsStateWithLifecycle()
    val checkpointSettings by ai.antigem.data.checkpoint.ProjectCheckpoints.settings.collectAsStateWithLifecycle()
    var restoreSheetFor by remember(currentConv?.id, currentConv?.workspaceUri, currentConv?.agent) { mutableStateOf<Pair<ChatMessage, ai.antigem.data.checkpoint.CheckpointSummary>?>(null) }
    var trackProjectAsk by remember(currentConv?.id, currentConv?.workspaceUri) { mutableStateOf<Pair<ai.antigem.data.checkpoint.CheckpointProjectState, String>?>(null) }
    val askedTrackProjects = remember { mutableSetOf<Pair<String, String>>() }
    val newChatProjectPath = ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
    val newChatEmpty = messages.isEmpty()
    LaunchedEffect(newChatProjectPath, newChatEmpty, checkpointSettings?.mode, currentConv?.isCloud) {
        val path = newChatProjectPath ?: return@LaunchedEffect
        if (!newChatEmpty || currentConv?.isCloud == true) return@LaunchedEffect
        if (checkpointSettings?.mode != ai.antigem.data.checkpoint.CheckpointSettings.MODE_SELECTED) return@LaunchedEffect
        val storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope()
        val requestKey = storage to path
        if (requestKey in askedTrackProjects) return@LaunchedEffect
        delay(400) // the project picker closes first
        val st = ai.antigem.data.checkpoint.ProjectCheckpoints.projectState(path, storage).getOrElse {
            AppToastHelper.showToast(it.message ?: "无法读取项目检查点设置", ChatToastType.ERROR)
            return@LaunchedEffect
        }
        if (st.shouldAsk) {
            askedTrackProjects.add(requestKey)
            trackProjectAsk = st to storage
        }
    }
    val isConversationsLoading by viewModel.isConversationsLoading.collectAsStateWithLifecycle()
    val hasReceivedInitialSync by viewModel.hasReceivedInitialSync.collectAsStateWithLifecycle()

    val agySlashScope = ai.antigem.data.remote.SlashCommandsCache.Scope(
        agyHubUrl,
        cascadeId = currentConv?.id.orEmpty().takeIf {
            currentConv?.title != "New Chat" && conversations.any { conv -> conv.id == it }
        }.orEmpty(),
        workspaceUri = currentConv?.workspaceUri.orEmpty().let {
            if (it.isBlank() || it.startsWith("file://")) it else "file://$it"
        },
        projectId = currentConv?.cloudProjectId.orEmpty()
    )
    val allSlashCommands = if (isAgyChat) {
        val agySlashSnapshot by ai.antigem.data.remote.SlashCommandsCache.snapshot.collectAsStateWithLifecycle()
        val agyAccountRevision by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
        LaunchedEffect(agySlashScope, systemConnectionState.isHubOnline, agyAccountRevision.accountRevision, agyAccountRevision.generation) {
            if (systemConnectionState.isHubOnline) {
                ai.antigem.data.remote.SlashCommandsCache.getCommands(agyHubUrl, scope = agySlashScope)
            }
        }
        agySlashSnapshot.items.takeIf { agySlashSnapshot.scope == agySlashScope }.orEmpty()
    } else emptyList()
    val codexSlashCommands = if (isCodexChat) codexBackend.slashCommands.collectAsStateWithLifecycle().value else emptyList()
    val openCodeSlashCommands = if (isOpenCodeChat) openCodeBackend.slashCommands.collectAsStateWithLifecycle().value else emptyList()
    val paseoSlashCommands = if (isPaseoChat) viewModel.paseoBackend.slashCommands.collectAsStateWithLifecycle().value else emptyList()
    // each agent's own list (what it really loads: the user's, the plugins' and the project's skills, its commands)
    val effectiveSlashCommands = when {
        isAcpChat -> backendControls?.takeIf { it.conversationId == currentConv?.id }?.commands.orEmpty().map { command ->
            ai.antigem.data.remote.SlashCommandItem(
                name = command.label,
                command = "/" + command.id.trimStart('/'),
                description = command.description,
                type = "command",
                argumentHint = command.argumentHint
            )
        }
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
            val curId = currentConv?.id
            val isExisting = currentConv != null && currentConv?.title != "New Chat" && conversations.any { it.id == currentConv?.id }
            if (!curId.isNullOrBlank() && curId != "new" && isExisting && messages.isEmpty()) {
                viewModel.startPersistentStream(curId)
            }
        }
    }

    // Granular block-level feed item expansion from pre-warmed background cache (0ms UI thread work)
    // model ids → display names for the "Switched to …" dividers (Claude: resolved ids; Antigravity: enum names)
    val claudeModelInfos = if (isClaudeChat) claudeBackend.modelInfos.collectAsStateWithLifecycle().value else emptyList()
    val modelNameOf: (String) -> String = remember(isClaudeChat, claudeModelInfos, availableModels) {
        val names = mutableMapOf<String, String>()
        if (isClaudeChat) {
            // First match by resolved id takes precedence over the configured alias.
            claudeModelInfos.filter { it.value != "default" }.forEach { model ->
                val id = model.resolvedModel
                if (id != null) names.putIfAbsent(id, model.displayName)
            }
            claudeModelInfos.forEach { model -> names.putIfAbsent(model.value, model.displayName) }
        } else {
            availableModels.forEach { model ->
                names.putIfAbsent(model.id, model.displayName)
                names.putIfAbsent(model.key, model.displayName)
            }
        }
        val resolve: (String) -> String = { id ->
            if (isClaudeChat) names[id]?.takeIf { it.isNotBlank() } ?: id.removePrefix("claude-")
            else names[id] ?: id
        }
        resolve
    }
    // Fresh LazyListState per conversation — restores saved position if returning, or initializes directly at bottom
    val convKey = currentConv?.id ?: "empty"
    val defaultFoldMinimum by viewModel.authPreferences.completedToolFoldMinimum.collectAsStateWithLifecycle(initialValue = 0)
    val shouldFoldTools = chatDisplayPolicy.mode != ai.antigem.domain.model.ChatDisplayMode.DETAILED
    val foldMinimum = defaultFoldMinimum.takeIf { it >= 2 } ?: 1
    var expandedToolRuns by remember(convKey) { mutableStateOf(emptySet<String>()) }
    data class FeedInput(
        val messages: List<ChatMessage>,
        val model: String,
        val names: (String) -> String,
        val policy: ai.antigem.domain.model.ChatDisplayPolicy,
        val expanded: Set<String>,
        val minimum: Int,
    )
    val feedInputs by rememberUpdatedState(
        FeedInput(messages, selectedModelId, modelNameOf, chatDisplayPolicy, expandedToolRuns, foldMinimum)
    )
    val feedItems by key(convKey) {
        produceState(emptyList<ChatFeedItem>()) {
            val parser = ChatFeedCache.SessionParser()
            var previousInput: FeedInput? = null
            var previousFeed: List<ChatFeedItem> = emptyList()
            snapshotFlow { feedInputs }.conflate().collect { input ->
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val previous = previousInput
                    val items = if (previous != null && previous.messages === input.messages &&
                        previous.model == input.model && previous.names === input.names) previousFeed
                    else ChatFeedCache.buildFeedItems(input.messages, input.model, dividers = true,
                        modelName = input.names, parser = parser)
                    previousInput = input
                    previousFeed = items
                    val streamingReplies = input.messages.filter { it.isStreaming }.mapTo(HashSet()) { it.id }
                    parser.applyDisplayPolicy(
                        items = items,
                        streamingReplies = streamingReplies,
                        policy = input.policy,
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

    // Only completed message revisions require prewarming. Use the actual display theme.
    LaunchedEffect(convKey, isDarkTheme) {
        var previous = emptyList<ChatMessage>()
        snapshotFlow { ChatFeedCache.prewarmWindow(feedInputs.messages) }.conflate().collect { recent ->
            val changed = recent.filterNot { it in previous }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                ChatFeedCache.prewarm(changed, isDark = isDarkTheme)
            }
            previous = recent
        }
    }


    // Scroll to bottom when user explicitly sends a message (instant)
    LaunchedEffect(userSentMessageTrigger) {
        if (userSentMessageTrigger > 0 && feedItems.isNotEmpty()) {
            shouldAutoScroll = true
            listState.scrollToItem(feedItems.size)
        }
    }

    val showWorkingRow = rememberChatTailWorkingRow(
        convKey = convKey,
        messages = messages,
        activeRunState = activeRunState,
        isActivelyRunning = isActivelyRunning,
        feedItems = feedItems,
        shouldAutoScroll = shouldAutoScroll,
        isUserDragging = isUserDragging,
        listState = listState,
        pendingNativeInteraction = (isClaudeChat && claudePending.isNotEmpty()) ||
            (isOpenCodeChat && openCodePending.isNotEmpty()) ||
            (isCodexChat && codexPending.isNotEmpty()) ||
            (isPaseoChat && paseoPermission != null),
    )

    val rawCurrentModel = if (isAcpChat) {
        enabledModels.find { it.id == selectedModelId } ?: AiModel(selectedModelId, "选择模型")
    } else if (isPaseoChat) {
        val activeProvider = currentConv?.paseoProvider ?: paseoSelection.provider
        val activeModel = selectedModelId.ifBlank { paseoSelection.model.orEmpty().takeIf { currentConv?.id?.startsWith("paseo-draft:") == true }.orEmpty() }
        AiModel(
            id = activeModel.ifBlank { activeProvider.orEmpty() },
            displayName = paseoProviders.firstOrNull { it.id == activeProvider }?.models
                ?.firstOrNull { it.id == activeModel }?.label
                ?: activeModel.takeIf(String::isNotBlank)
                ?: stringResource(R.string.main_ui_choose_model),
            family = ai.antigem.domain.model.ModelFamily.OTHER
        )
    } else if (isClaudeChat) {
        availableModels.find { it.id == selectedModelId } ?: AiModel(
            id = selectedModelId.ifBlank { "default" },
            displayName = when {
                isRefreshingModels -> stringResource(R.string.main_ui_loading_models)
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
        val focusedUsage by viewModel.focusedPaseoUsage.collectAsStateWithLifecycle()
        focusedUsage?.takeIf { it.first == currentConv?.id }?.second
    } else null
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

    val activeChatProject by IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val usedProjects by IdeDaemonManager.projects.collectAsStateWithLifecycle()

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

    BackHandler(enabled = isVisible && showArtifactsDrawer) {
        showArtifactsDrawer = false
    }

    BackHandler(enabled = isVisible && conversationBackStack.isNotEmpty() && !drawerState.isOpen && drawerState.targetValue != DrawerValue.Open && !showArtifactsDrawer) {
        navigateBackConversation()
    }

    val currentUriHandler = androidx.compose.ui.platform.LocalUriHandler.current

    // tapped paths that are not Markdown: text opens in the IDE, anything else (video, PDF, archive…) asks which app
    val fileLinkOpener = ai.antigem.ui.files.rememberFileLinkOpener(
        onOpenedInIde = onNavigateToIde,
        onPreviewMarkdown = { mdPath ->
            scope.launch {
                val content = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val f = File(mdPath)
                    if (f.isFile && f.canRead()) runCatching { f.readText() }.getOrNull()
                    else IdeApiClient.readFile(mdPath)
                }
                if (content != null) activeMarkdownDoc = mdPath to content
                else AppToastHelper.showToast(context.getString(R.string.workspace_file_cannot_read, File(mdPath).name), ChatToastType.ERROR)
            }
        },
        onShowFolder = onNavigateToFiles?.let { showFiles ->
            { folder: String ->
                ai.antigem.data.files.ExplorerNav.open("screen", folder)
                showFiles()
            }
        }
    )

    val linkWorkspace = currentConv?.workingDirectory?.takeIf { it.isNotBlank() } ?: currentConv?.workspaceUri
    val commitWorkspace = currentConv?.takeUnless { it.isCloud || it.siwcAccountId != null }?.workspaceUri
        ?.removePrefix("file://")?.takeIf { it.startsWith("/") }
    val gitLinkScope = ai.antigem.data.local.RustPublicServices.gitConnectionScope()
    val fileLinkHandler = remember(scope, conversations, currentConv?.id, linkWorkspace, commitWorkspace, gitLinkScope, listState, feedItems.size, isAtBottom) {
        FileLinkHandler(
            onOpenCommit = commitWorkspace?.let { project -> { hash: String ->
                if (gitLinkScope == ai.antigem.data.local.RustPublicServices.gitConnectionScope()) {
                    IdeDaemonManager.requestCommitReference(project, hash)
                    onNavigateToIde()
                } else AppToastHelper.showToast("Git 连接或运行环境已变化，请重新打开引用。", ChatToastType.ERROR)
            } },
            onOpenFile = { rawUrl ->
                try {
                    if (rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true) || rawUrl.startsWith("content://", true)) {
                        currentUriHandler.openUri(rawUrl)
                    } else {
                        val reference = parseChatSourceReference(rawUrl)
                        val cleanPath = resolveChatFileLink(reference.path, linkWorkspace)
                        if (cleanPath.isNotBlank()) fileLinkOpener.open(cleanPath, reference.line, reference.column)
                    }
                } catch (e: Exception) {
                    Log.e("ChatScreen", "Error opening file link $rawUrl", e)
                }
            },
            onOpenWith = { rawUrl ->
                val path = resolveChatFileLink(parseChatSourceReference(rawUrl).path, linkWorkspace)
                if (path.isNotBlank()) fileLinkOpener.openWith(path)
            },
            onShowDetails = { rawUrl ->
                val cleanPath = resolveChatFileLink(parseChatSourceReference(rawUrl).path, linkWorkspace)
                activeFileDetailsPath = cleanPath
            },
            onOpenAgentDiff = { eventId, entry ->
                val path = resolveChatFileLink(entry.path.removePrefix("file://"), linkWorkspace)
                if (entry.diffPreview.isNotBlank() && path.isNotBlank()) {
                    IdeDaemonManager.openDiffTab(path, entry.diffPreview, isStaged = false,
                        agentEventId = "${currentConv?.id.orEmpty()}:$eventId")
                    onNavigateToIde()
                }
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
                    AppToastHelper.showToast(context.getString(R.string.main_ui_this_conversation_doesn_t_exist), ChatToastType.ERROR)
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


    val paseoDraft = currentConv?.id?.startsWith("paseo-draft:") == true
    val boundPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == currentConv?.paseoWorkspaceId }
    val conversationDirectory = currentConv?.workspaceUri.orEmpty().removePrefix("file://")
    val usesAppProject = paseoDraft && paseoConfig.mode == PaseoConnectionMode.AUTO
    val defaultPaseoWorkspace = paseoWorkspaces.firstOrNull { it.id == paseoSelection.workspaceId }

    val reviewConversationId = currentConv?.id?.takeIf {
        isAgyChat && !isReadOnlyChat && currentConv?.isCloud != true &&
            systemConnectionState.isHubOnline && conversations.any { conv -> conv.id == it }
    }
    var nativeReviewOpen by remember(reviewConversationId, agyHubUrl) { mutableStateOf(false) }
    var nativeTerminalsOpen by remember(reviewConversationId, agyHubUrl) { mutableStateOf(false) }

    // Create the header outside the drawer content so each lambda captures only its own dependencies.
    val chatTopBar: @Composable () -> Unit = {
        ChatTopBar(
            viewModel = viewModel,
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
            agentEntries = agentEntries,
            systemConnectionState = systemConnectionState,
            isLocalToolsInstalled = isLocalToolsInstalled,
            isAtBottom = isAtBottom,
            conversationBackStack = conversationBackStack,
            onClearConversationBackStack = { conversationBackStack.clear() },
            onNavigateBackConversation = navigateBackConversation,
            onOpenProjectPicker = { if (isSiwcChat) pickSiwc() else showProjectPickerDialog = true },
            onOpenPaseoWorkspaceDialog = { showPaseoWorkspaceDialog = true },
            onOpenChatTelemetry = { showSessionStats = true },
            sessionStatsOpen = showSessionStats,
            onDismissSessionStats = { showSessionStats = false },
            showTopContext = showTopContext,
            longPressOpensModel = capsuleLongPress == ai.antigem.data.preferences.CapsuleLongPressAction.MODEL && !isReadOnlyChat,
            onOpenModelPicker = { showModelSelector = true },
            contextState = activeContextState,
            sessionUsage = activeSessionUsage,
            reportedUsage = activeReportedUsage,
            onOpenNativeReview = reviewConversationId?.let { { nativeReviewOpen = true } },
            onOpenNativeTerminals = reviewConversationId?.let { { nativeTerminalsOpen = true } },
            onOpenLocalServerOutput = { showLocalServerOutputDialog = true },
            enabledAgents = enabledAgents,
            newChatAgent = newChatAgent,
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
            isAgyAcpChat && agyAcpAccount?.state == "unauthenticated" -> agyEntry
            isAgyChat -> agyEntry
            isClaudeChat -> claudeSessionEntry?.takeUnless {
                claudeChatState != claudeOwnerState && !serverRestarting
            }
            isOpenCodeChat -> openCodeEntry
            isCodexChat -> codexSessionEntry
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
        scrollDirection = scrollDirection,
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
        onPendingMessageAction = { pendingMessageAction = it },
        onRestoreCheckpoint = { restoreSheetFor = it },
        onOpenArtifactsDrawer = { showArtifactsDrawer = true },
        onSetExpandedToolRuns = { expandedToolRuns = it },
        onUserSentMessage = { userSentMessageTrigger++ },
        onHideScrollButton = { showScrollButton = false },
        onPauseFollowTail = { shouldAutoScroll = false; showScrollButton = false },
        onOpenBackgroundTasks = when {
            reviewConversationId != null -> { { nativeTerminalsOpen = true } }
            !isReadOnlyChat && isCodexChat && currentConv?.sessionId?.isNotBlank() == true && currentConv?.isCloud != true ->
                { { showCodexBackgroundTerminals = true } }
            else -> null
        },
        onOpenAgyNativeChild = { childId ->
            if (isAgyAcpChat && !isReadOnlyChat) {
                nativeLiveChildId = childId
                nativeChildrenConversation = currentConv?.id
            }
        },
        onOpenCodexNativeChild = { childId ->
            if (isCodexChat) {
                nativeLiveChildId = childId
                nativeChildrenConversation = currentConv?.id
            }
        },
        onQuote = { quoted ->
            if (quoted.isNotBlank() && !isReadOnlyChat) {
                val limit = 12000
                val excerpt = quoted.take(limit) + if (quoted.length > limit) "\n" + context.getString(R.string.agclio_gesture_quote_truncated) else ""
                val reference = excerpt.lines().joinToString("\n") { "> $it" }
                val draft = inputState.text.toString()
                inputState.setTextAndPlaceCursorAtEnd(listOf(draft.trimEnd(), reference).filter { it.isNotBlank() }.joinToString("\n\n") + "\n\n")
                AppToastHelper.showToast(context.getString(R.string.agclio_gesture_quote_added), ChatToastType.SUCCESS)
            }
        }
    )
    var showModelPopover by remember(currentConv?.id) { mutableStateOf(false) }
    var composerWidthPx by remember { mutableIntStateOf(0) }
    val composerUiState = ChatComposerUiState(
        currentConv = currentConv,
        draftAgent = newChatAgent,
        routedControls = backendControls,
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
        openCodeState = if (isOpenCodeChat) scopedOpenCodeState ?: openCodeState else openCodeState,
        codexState = if (isCodexChat) scopedCodexState ?: codexState else codexState,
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
        systemConnectionState = systemConnectionState,
        isAgyChat = isAgyChat,
        isClaudeChat = isClaudeChat,
        isOpenCodeChat = isOpenCodeChat,
        isCodexChat = isCodexChat,
        isPaseoChat = isPaseoChat,
        isReadOnlyChat = isReadOnlyChat,
        isActivelyRunning = isActivelyRunning,
        isBackgroundActive = isBackgroundActive,
        serverRestarting = currentRestarting,
        agyNotInstalled = agyNotInstalled && isAgyChat,
        activeRunState = activeRunState,
        activeContextState = activeContextState,
        activeSessionUsage = activeSessionUsage,
        isAttachmentMenuOpen = showAttachmentSelector,
        isModelPopoverOpen = showModelPopover,
        showModelQuota = showModelQuota,
        showContextUsage = showContextUsage && !showTopContext,
        contextAtComposerTop = contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_TOP
    )
    val composerCallbacks = ChatComposerCallbacks(
        openClaudeSetup = openClaudeSetup,
        handleClaudeCommand = handleClaudeCommand,
        handleCodexCommand = handleCodexCommand,
        showToast = { msg, type -> showToast(msg, type) },
        onOpenClaudeLogin = openClaudeChatLogin,
        onOpenCloudProjects = { showCloudProjects = true },
        onOpenCloudPreview = { showCloudPreview = true },
        onOpenCloudRunCommand = { showCloudRunCommand = true },
        onOpenModelSelector = { showModelSelector = true },
        onPickSiwc = pickSiwc,
        onSetModelPopoverOpen = { showModelPopover = it },
        onOpenAttachmentSelector = { if (attachmentAnchor != null) showAttachmentSelector = true },
        onOpenStopConfirm = { showStopConfirmDialog = true },
        onOpenPaseoUsage = { showSessionStats = true },
        onSetPaseoDelegateParent = { paseoDelegateParent = it },
        onSetPaseoFoldOverride = { fold ->
            ChatDisplayPrefs.update(chatDisplayPolicy.copy(mode = if (fold == false)
                ai.antigem.domain.model.ChatDisplayMode.DETAILED else ai.antigem.domain.model.ChatDisplayMode.STANDARD))
        },
        onSetPaseoTurnBehavior = { paseoTurnBehavior = it },
        onSetExpandedToolRuns = { expandedToolRuns = it },
        onUserSentMessage = { userSentMessageTrigger++ },
        onOpenChatTelemetry = { showSessionStats = true },
        onOpenTerminal = onNavigateToTerminal,
        onOpenAgyPermissions = { useAcp ->
            if (useAcp && currentConv?.sessionId?.isNotBlank() == true && agyAcpSessionRuntimeId == null) {
                ai.antigem.ui.components.AppToastHelper.showToast("AGY 会话所属运行环境尚未读取。", ai.antigem.ui.components.ChatToastType.INFO)
            } else {
                requestedAgySettingsProtocol = useAcp
                requestedAgyConfigRuntimeId = agyAcpSessionRuntimeId.takeIf { useAcp }
                requestedAgyConfigWorkspace = currentConv?.workspaceUri.takeIf { useAcp }
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.COMMANDS
                showSettingsDialog = true
            }
        },
        onOpenCodexPermissions = {
            requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE
            codexSettingsPage = ai.antigem.ui.codex.CodexSettingsPage.PERMISSIONS
            showSettingsDialog = true
        }
    )
    val chatVisualStyle by ChatDisplayPrefs.visualStyle.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalChatVisualStyle provides chatVisualStyle,
        LocalChatDisplayMode provides chatDisplayPolicy.mode,
        LocalFileLinkHandler provides fileLinkHandler,
        androidx.compose.ui.platform.LocalUriHandler provides safeUriHandler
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
                gesturesEnabled = isVisible,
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
                onOpenPaseoSettings = {
                    requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.PASEO
                    showSettingsDialog = true
                },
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
        currentConv?.id?.takeIf { it.isNotBlank() && isCodexChat }?.let { conversationId ->
            if (showCodexBackgroundTerminals) {
                CodexBackgroundTerminalsSheet(codexBackend, conversationId) { showCodexBackgroundTerminals = false }
            }
            if (showCodexGoal) {
                CodexGoalSheet(codexBackend, conversationId) { showCodexGoal = false }
            }
        }
        nativeChildrenConversation?.takeIf { it == currentConv?.id }?.let { conversationId ->
            if (isAgyAcpChat) AgyNativeChildHistorySheet(viewModel.acpBackend, conversationId,
                initialLiveChildId = nativeLiveChildId, onOpenTasksTerminal = {
                    nativeChildrenConversation = null
                    nativeLiveChildId = null
                    viewModel.setNativeTerminalOpen(true)
                    showNativeCliTerminal = true
                }) {
                nativeChildrenConversation = null
                nativeLiveChildId = null
            }
            else if (isCodexChat) CodexNativeChildrenSheet(codexBackend, conversationId,
                initialChildId = nativeLiveChildId) {
                nativeChildrenConversation = null
                nativeLiveChildId = null
            }
        }
        if (showNativeCliTerminal) {
            androidx.compose.runtime.DisposableEffect(viewModel) {
                viewModel.setNativeTerminalOpen(true)
                onDispose { viewModel.setNativeTerminalOpen(false) }
            }
            val activeAgent = currentConv?.agent ?: newChatAgent
            val detectedBinary = when (activeAgent) {
                ai.antigem.domain.model.AgentKind.OPENCODE -> openCodeStatus?.binary
                ai.antigem.domain.model.AgentKind.CODEX -> codexStatus?.binary
                else -> null
            }
            ai.antigem.ui.components.NativeCliTerminalDialog(
                agent = activeAgent,
                // ACP's app-local conversation ID is not the native CLI's
                // resumable ID. Until native history handoff is verified,
                // launch the built-in AGY as an independent terminal.
                conversationId = currentConv?.id.takeUnless { isAcpChat || activeAgent == ai.antigem.domain.model.AgentKind.AGY },
                workingDir = conversationDirectory.takeIf { it.isNotBlank() },
                isFrontendTurnActive = isActivelyRunning && !isAcpChat,
                onStopFrontendTurn = { viewModel.stopStreaming() },
                onDismissAndRefresh = {
                    showNativeCliTerminal = false
                    // AGY is an independent native terminal, not a verified handoff.
                    if (activeAgent != ai.antigem.domain.model.AgentKind.AGY) viewModel.refreshCurrentConversation()
                    viewModel.setNativeTerminalOpen(false)
                },
                binaryOverride = detectedBinary,
                sessionRuntimeId = currentConv?.id?.let { id ->
                    when (activeAgent) {
                        ai.antigem.domain.model.AgentKind.CODEX -> viewModel.codexBackend.nativeRuntimeId(id)
                        ai.antigem.domain.model.AgentKind.OPENCODE -> viewModel.openCodeBackend.nativeRuntimeId(id)
                        else -> null
                    }
                },
                verifySameSessionHandoff = when (activeAgent) {
                    ai.antigem.domain.model.AgentKind.CODEX -> { threadId -> viewModel.codexBackend.verifyNativeTuiHandoff(threadId) }
                    ai.antigem.domain.model.AgentKind.OPENCODE -> { sessionId -> viewModel.openCodeBackend.verifyNativeTuiHandoff(sessionId) }
                    ai.antigem.domain.model.AgentKind.CLAUDE -> { sessionId -> viewModel.claudeBackend.verifyNativeTuiHandoff(sessionId) }
                    else -> null
                }
            )
        }
        ChatPaseoDialogsHost(
            paseoBackend = viewModel.paseoBackend,
            currentConv = currentConv,
            isPaseoChat = isPaseoChat,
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
        val overlayHeader = messages.isNotEmpty() &&
            (!(isPaseoChat || isSiwcChat) || conversationError.isNullOrBlank())
        // Header and status share the timeline capture; neither overlay is in that source.
        DsMaterialHost {
        Scaffold(
            snackbarHost = {},
            topBar = {
                Box {
                    Box(Modifier.matchParentSize().dsTopEdgeMaterial(
                        base = MaterialTheme.colorScheme.background,
                        backdrop = isVisible && overlayHeader
                    ))
                    chatTopBar()
                }
            },
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.statusBars
        ) { paddingValues ->
            val layoutDirection = LocalLayoutDirection.current
            // Synchronized container that moves seamlessly with the IME keyboard
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        start = paddingValues.calculateStartPadding(layoutDirection),
                        end = paddingValues.calculateEndPadding(layoutDirection),
                        top = if (overlayHeader) 0.dp else paddingValues.calculateTopPadding(),
                        bottom = paddingValues.calculateBottomPadding()
                    )
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                if (isPaseoChat || isSiwcChat) {
                    if (!conversationError.isNullOrBlank()) {
                        Text(conversationError.orEmpty(), modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                val overlayStatus = visibleRunSnapshot?.takeIf {
                    !statusInWorkspace && !isReadOnlyChat && slashTrigger == null && mentionTrigger == null
                }
                val overlayPadding = if (overlayStatus != null) {
                    with(density) { floatingStatusHeight.toDp() }
                } else 0.dp
                Box(Modifier.weight(1f).fillMaxWidth()) {
                        ChatTimeline(
                            modifier = Modifier.matchParentSize().dsMaterialSource(isVisible && (overlayHeader || overlayStatus != null)),
                            viewModel = viewModel,
                            listState = listState,
                            emptyScrollState = emptyScrollState,
                            inputState = inputState,
                            state = timelineUiState,
                            callbacks = timelineCallbacks,
                            bottomOverlayPadding = overlayPadding,
                            topOverlayPadding = if (overlayHeader) paddingValues.calculateTopPadding() else 0.dp
                        )
                        overlayStatus?.let { snapshot ->
                            ai.antigem.ui.components.TurnStatusPill(
                                snapshot = snapshot,
                                modifier = Modifier.align(Alignment.BottomStart)
                                    .onSizeChanged { floatingStatusHeight = it.height }
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                onClick = composerCallbacks.onOpenChatTelemetry,
                                floatingBackdrop = true
                            )
                        }
                }
                ChatComposerArea(
                    viewModel = viewModel,
                    inputState = inputState,
                    chatInputFocusRequester = chatInputFocusRequester,
                    fileLinkHandler = fileLinkHandler,
                    state = composerUiState,
                    callbacks = composerCallbacks,
                    composerWidthPx = composerWidthPx,
                    onComposerWidthChanged = { composerWidthPx = it },
                    onAttachmentAnchorChanged = { attachmentAnchor = it },
                    onDockedQuestionChanged = { dockedQuestionId = it },
                    onTurnStatusChanged = { snapshot, inWorkspace ->
                        visibleRunSnapshot = snapshot
                        statusInWorkspace = inWorkspace
                    },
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
        ChatModelSheetsHost(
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
            quotaSummary = quotaSummary,
            isRefreshingModels = isRefreshingModels,
            showModelSelector = showModelSelector,
            onRefreshQuotas = { viewModel.refreshQuotas(force = true, showToastFeedback = true) },
            onSelectModel = { modelId -> viewModel.selectModel(modelId) },
            onOpenCodexSettings = { openCodexSettings = true; showSettingsDialog = true },
            onOpenOpenCodeProviders = {
                openCodeSettingsPage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                showSettingsDialog = true
            },
            onOpenPaseoSettings = {
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.PASEO
                showSettingsDialog = true
            },
            onDismissModelSelector = { showModelSelector = false }
        )
    }

    // Settings Full-Screen Animated Overlay
    val dismissSettings = {
        showSettingsDialog = false
        claudeSettingsPage = null
        requestedSettingsSection = null
        requestedAgySettingsProtocol = null
        requestedAgyConfigRuntimeId = null
        requestedAgyConfigWorkspace = null
        openOpenCodeSettings = false
        openCodeSettingsPage = null
        openCodexSettings = false
        codexSettingsPage = null
        codexMcpThreadId = null
        claudeMcpConversation = null
        openCodeMcpConversation = null
    }
    AnimatedVisibility(
        visible = showSettingsDialog,
        enter = AppMotion.Transitions.sidePanelEnter(LocalReducedMotion.current),
        exit = if (skipSettingsExit) androidx.compose.animation.ExitTransition.None
            else AppMotion.Transitions.sidePanelExit(LocalReducedMotion.current),
        modifier = Modifier.fillMaxSize()
    ) {
        SettingsDialog(
            isActive = isVisible && showSettingsDialog,
            authPreferences = viewModel.authPreferences,
            agyBackend = viewModel.agyBackend,
            mcpManager = viewModel.mcpManager,
            pluginsManager = viewModel.pluginsManager,
            securityManager = viewModel.securityManager,
            claude = claudeSettingsDeps,
            openCode = viewModel.openCodeBackend,
            codex = viewModel.codexBackend,
            paseo = viewModel.paseoBackend,
            agyStatus = agyHubEntry?.takeIf { it.agent in enabledAgents },
            enabledAgents = enabledAgents,
            isApplyingAgents = isApplyingAgents,
            onApplyAgents = { viewModel.applyAgents(it) },
            initialSection = requestedSettingsSection
                ?: if (openOpenCodeSettings) ai.antigem.ui.settings.SettingsSection.OPENCODE
                else if (openCodexSettings) ai.antigem.ui.settings.SettingsSection.CODEX else null,
            agySettingsUseAcp = requestedAgySettingsProtocol.takeIf {
                requestedSettingsSection == ai.antigem.ui.settings.SettingsSection.COMMANDS ||
                    requestedSettingsSection == ai.antigem.ui.settings.SettingsSection.MCP
            },
            agyConfigRuntimeId = requestedAgyConfigRuntimeId,
            agyConfigWorkspace = requestedAgyConfigWorkspace,
            initialClaudePage = claudeSettingsPage,
            initialOpenCodePage = openCodeSettingsPage,
            initialCodexPage = codexSettingsPage,
            codexMcpThreadId = codexMcpThreadId,
            claudeMcpConversation = claudeMcpConversation,
            openCodeMcpConversation = openCodeMcpConversation,
            onInstallLocalTools = { showLocalToolsInstallDialog = true },
            onOpenLocalTerminal = onNavigateToTerminal,
            onOpenProject = { project ->
                IdeDaemonManager.setActiveProject(project)
                viewModel.onProjectChanged(project.path)
            },
            onDismiss = dismissSettings,
            onPredictiveDismiss = {
                skipSettingsExit = true
                dismissSettings()
            }
        )
    }

    ChatClaudeDialogsHost(
        claudeAccount = viewModel.claudeAccount,
        claudeBackend = claudeBackend,
        showLogin = showClaudeLogin,
        onDismissLogin = { showClaudeLogin = false },
        showUsage = showClaudeUsage,
        onDismissUsage = { showClaudeUsage = false }
    )

    // asked once the local environment (rootfs) is installed, before the local server starts
    // First-launch setup, one full-screen step at a time: the agents, then the terminal icon (that one waits for the
    // agent choice so the two never show at once). The steps are numbered while both are still to do.
    val agentStepPending = !hasChosenAgents &&
        (isLocalToolsInstalled || AuthPreferences.currentRemoteMode)
    val launcherStepPending = !hasSeenTerminalLauncherOnboarding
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
        // This is a global account overview; use the selected environment, not the open chat's owner.
        val acpAccount = observedAgyAcpAccount?.takeIf { it.runtimeId == agyAcpRuntime.id }
        val overviewAgy = if (selectedAgyAcpMode) {
            val ready = acpAccount?.state == "authenticated" || acpAccount?.verifiedSession == true
            val signedOut = acpAccount?.state == "unauthenticated"
            ai.antigem.ui.agents.AgentStatusEntry(
                agent = ai.antigem.domain.model.AgentKind.AGY,
                label = when {
                    ready -> "ACP · 已登录"
                    signedOut -> "ACP · 未登录"
                    else -> "ACP · 待验证"
                },
                color = if (ready) ai.antigem.theme.AppColors.success
                    else androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                isReady = ready, isSignedOut = signedOut
            )
        } else agyHubEntry
        val overviewProviders by openCodeBackend.connectedProviders.collectAsStateWithLifecycle()
        val overviewOpenCode = ai.antigem.ui.agents.openCodeStatusEntry(
            state = openCodeState, status = openCodeStatus,
            serverRestarting = if (nativeOpenCode) rustRestarting else serverRestarting,
            onSetup = {}, onRestartServer = {}, onRetry = {}
        )
        ai.antigem.ui.agents.AccountsDialog(
            agy = overviewAgy?.takeIf { it.agent in enabledAgents },
            agyIdentity = if (selectedAgyAcpMode) acpAccount?.email else if (agyAuthInfo.isLoggedIn)
                listOf(agyAuthInfo.email, agyAuthInfo.userTier.ifBlank { agyAuthInfo.planName })
                    .filter { it.isNotBlank() }.joinToString(" · ") else null,
            onAgySettings = {
                scope.launch { drawerState.close() }
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.AGY_CLI
                showSettingsDialog = true
            },
            claude = claudeEntry?.takeIf { it.agent in enabledAgents },
            claudeIdentity = claudeStatus?.auth?.takeIf { it.loggedIn }?.email,
            onClaudeSettings = {
                scope.launch { drawerState.close() }
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.CLAUDE_PAGE
                claudeSettingsPage = ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT
                showSettingsDialog = true
            },
            codex = codexEntry?.takeIf { it.agent in enabledAgents },
            codexIdentity = codexAccount?.let { account ->
                listOfNotNull(account.email, account.plan?.replaceFirstChar { it.uppercase() })
                    .filter { it.isNotBlank() }.joinToString(" · ")
            },
            onCodexSettings = {
                scope.launch { drawerState.close() }
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE
                codexSettingsPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                showSettingsDialog = true
            },
            openCode = overviewOpenCode.takeIf { it.agent in enabledAgents },
            openCodeIdentity = overviewProviders.takeIf { it.isNotEmpty() }?.let {
                if (it.size <= 2) it.joinToString(", ") else stringResource(R.string.main_ui_providers, it.size)
            },
            onOpenCodeSettings = {
                scope.launch { drawerState.close() }
                requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.OPENCODE_PAGE
                openCodeSettingsPage = if (overviewOpenCode.isReady) ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                    else ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER
                showSettingsDialog = true
            },
            onDismiss = { showAccountsDialog = false }
        )
    }

    // Project checkpoints: go back to before a message (files, chat, or both), with a preview
    restoreSheetFor?.let { (msg, cp) ->
        val conversationId = currentConv?.id
        val path = ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(currentConv?.workspaceUri)
        if (path == null || conversationId == null) {
            restoreSheetFor = null
        } else {
            ai.antigem.ui.checkpoint.CheckpointRestoreSheet(
                projectPath = path,
                checkpoint = cp,
                onDismiss = { restoreSheetFor = null },
                onRestoreChat = if (isReadOnlyChat || isAcpChat || isPaseoChat) null else {
                    {
                        val active = viewModel.currentConversation.value
                        if (active == null || active.id != conversationId || ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(active.workspaceUri) != path) {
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

    // Confirmation Dialog for Edit / Retry when deleting subsequent output
    pendingMessageAction?.let { action ->
        val cp = messageCheckpoints[action.message.id]
        val messageText = when {
            (isClaudeChat || isOpenCodeChat || isCodexChat) && action.type == MessageActionType.EDIT ->
                stringResource(R.string.chat_screen_this_chat_goes_back_to_right_before)
            isClaudeChat || isOpenCodeChat || isCodexChat ->
                stringResource(R.string.chat_screen_this_chat_goes_back_to_right_before_2, (if (isOpenCodeChat) "OpenCode" else if (isCodexChat) "Codex" else "Claude").toString())
            action.type == MessageActionType.EDIT ->
                stringResource(R.string.chat_screen_editing_this_message_will_delete_the_subsequent)
            else ->
                stringResource(R.string.chat_screen_retrying_will_delete_the_current_response_and)
        }
        val confirmText = when {
            (isClaudeChat || isOpenCodeChat || isCodexChat) && action.type == MessageActionType.EDIT -> stringResource(R.string.chat_screen_edit)
            action.type == MessageActionType.EDIT -> stringResource(R.string.chat_screen_edit_delete)
            else -> stringResource(R.string.chat_screen_regenerate)
        }
        DsConfirmDialog(
            title = if (action.type == MessageActionType.EDIT) stringResource(R.string.chat_screen_edit_message) else stringResource(R.string.chat_screen_regenerate_response),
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
                    userSentMessageTrigger++
                }
                pendingMessageAction = null
            },
            onDismiss = { pendingMessageAction = null },
            message = messageText,
            destructive = action.type == MessageActionType.EDIT && !(isClaudeChat || isOpenCodeChat || isCodexChat),
            content = if (action.type == MessageActionType.EDIT && cp != null) {
                {
                    // files go back only through the message's restore point (Settings → Project checkpoints)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                            .clickable {
                                restoreSheetFor = action.message to cp
                                pendingMessageAction = null
                            }
                            .padding(horizontal = 6.dp, vertical = 6.dp)
                    ) {
                        Icon(DsRoundedIcons.History, null, tint = ai.antigem.theme.AppColors.info, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.chat_screen_put_files_back_too_use_this_message), fontSize = 13.5.sp, color = ai.antigem.theme.AppColors.info)
                    }
                }
            } else null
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
        onOpenSkills = if (isSiwcChat) null else {
            {
                val draft = inputState.text.toString()
                if (findSlashTrigger(draft) == null) {
                    val separator = if (draft.isEmpty() || draft.last().isWhitespace()) "" else " "
                    inputState.setTextAndPlaceCursorAtEnd("$draft$separator/")
                }
                runCatching { chatInputFocusRequester.requestFocus() }
            }
        },
        onOpenMcp = when {
            isReadOnlyChat || isSiwcChat || isPaseoChat -> null
            isClaudeChat -> { { handleClaudeCommand(ai.antigem.data.agent.claude.ClaudeAppCommand.Mcp) } }
            isCodexChat -> { { handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.MCP) } }
            isOpenCodeChat -> { {
                openCodeMcpConversation = currentConv
                openCodeSettingsPage = ai.antigem.ui.opencode.OpenCodeSettingsPage.MCP
                showSettingsDialog = true
            } }
            isAgyChat || (isAgyAcpChat && !AuthPreferences.currentRemoteMode) -> { {
                if (isAgyAcpChat && currentConv?.sessionId?.isNotBlank() == true && agyAcpSessionRuntimeId == null) {
                    ai.antigem.ui.components.AppToastHelper.showToast("AGY 会话所属运行环境尚未读取。", ai.antigem.ui.components.ChatToastType.INFO)
                } else {
                    requestedAgySettingsProtocol = isAgyAcpChat
                    requestedAgyConfigRuntimeId = agyAcpSessionRuntimeId.takeIf { isAgyAcpChat }
                    requestedAgyConfigWorkspace = currentConv?.workspaceUri.takeIf { isAgyAcpChat }
                    requestedSettingsSection = ai.antigem.ui.settings.SettingsSection.MCP
                    showSettingsDialog = true
                }
            } }
            else -> null
        },
        onOpenNativeCli = if (!isSiwcChat && !isReadOnlyChat && !isPaseoChat && (currentConv?.acpProvider == null || isAgyAcpChat) &&
            currentConv?.isCloud != true && !AuthPreferences.currentRemoteMode) {
            {
                viewModel.setNativeTerminalOpen(true)
                showNativeCliTerminal = true
            }
        } else null,
        onOpenNativeChildren = if (!isReadOnlyChat && currentConv?.sessionId?.isNotBlank() == true &&
            currentConv?.isCloud != true && (isCodexChat || (isAgyAcpChat && !AuthPreferences.currentRemoteMode))) {
            { nativeLiveChildId = null; nativeChildrenConversation = currentConv?.id }
        } else null,
        onOpenCodexGoal = if (!isReadOnlyChat && isCodexChat && currentConv?.sessionId?.isNotBlank() == true &&
            currentConv?.isCloud != true) {
            { handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.GOAL) }
        } else null,
        onOpenCodexBackgroundTerminals = if (!isReadOnlyChat && isCodexChat && currentConv?.sessionId?.isNotBlank() == true &&
            currentConv?.isCloud != true) {
            { handleCodexCommand(ai.antigem.data.agent.codex.CodexChatBackend.AppCommand.BACKGROUND_TERMINALS) }
        } else null,
        showAttachFromFiles = showAttachFromFiles,
        onOpenAttachFromFiles = { showAttachFromFiles = true },
        onDismissAttachFromFiles = { showAttachFromFiles = false },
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
        agentStepPending = agentStepPending,
        launcherStepPending = launcherStepPending,
        setupSteps = setupSteps,
        onNavigateToIde = onNavigateToIde,
        onNavigateToTerminal = onNavigateToTerminal,
        onNavigateToFiles = onNavigateToFiles
    )
    if (showSiwcAccount) ai.antigem.ui.codex.SiwcAccountPage(onBack = { showSiwcAccount = false },
        onStartChat = { account -> showSiwcAccount = false; viewModel.openSiwcChat(account.id, fresh = true) })
    if (showSiwcOptions && isSiwcChat) siwcChat?.takeIf { it.account.id == currentConv?.siwcAccountId && it.currentConversation.value.id == currentConv?.id }?.let { chat ->
        ai.antigem.ui.codex.SiwcWorkOptionsPage(chat, onDismiss = { showSiwcOptions = false },
            onProjectStarted = { viewModel.focusSiwcCurrent(); showSiwcOptions = false },
            onAccount = { showSiwcOptions = false; showSiwcAccount = true })
    }
    } // End of Box
    } // End of CompositionLocalProvider
} // End of fun ChatScreen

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

