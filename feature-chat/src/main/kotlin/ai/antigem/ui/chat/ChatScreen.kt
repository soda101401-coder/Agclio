package ai.antigem.ui.chat

import ai.antigem.data.preferences.ChatDisplayPrefs
import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentBackendRegistry.Owner
import ai.antigem.ui.components.LocalChatVisualStyle
import ai.antigem.ui.components.LocalChatDisplayMode
import ai.antigem.ui.designsystem.DsRoundedIcons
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
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsConfirmDialog

private val AGY_MODEL_SUFFIX_REGEX =
    Regex("\\s*\\((Extra Low|Extra High|XHigh|Extra|Max|High|Medium|Low|Med|Thinking)\\)", RegexOption.IGNORE_CASE)

/** ACP and Paseo own their controls; a new native chat defaults to AGY. */
internal fun nativeChatAgent(agent: AgentKind?, acp: Boolean, paseo: Boolean): AgentKind? =
    if (acp || paseo) null else agent ?: AgentKind.AGY



/** Classify the focused conversation once, outside the large composable's flow analysis. */
private class ChatAgentMode(conversation: ai.antigem.domain.model.Conversation?) {
    private val owner = AgentBackendRegistry.classifyOwner(conversation)
    val isPaseo = owner == Owner.PASEO
    val isAcp = owner == Owner.ACP
    private val nativeAgent = nativeChatAgent(conversation?.agent, isAcp, isPaseo)
    val isClaude = nativeAgent == AgentKind.CLAUDE
    val isOpenCode = nativeAgent == AgentKind.OPENCODE
    val isCodex = nativeAgent == AgentKind.CODEX
    val isDsh = nativeAgent == AgentKind.DSH
    val isAgy = nativeAgent == AgentKind.AGY
}

/** Resolve the model pill once, retaining each native agent's own fallback semantics. */
@Composable
private fun chatDisplayModel(
    mode: ChatAgentMode,
    conversation: ai.antigem.domain.model.Conversation?,
    paseoSelection: ai.antigem.data.agent.paseo.PaseoSelectionState,
    paseoProviders: List<ai.antigem.data.agent.paseo.PaseoProvider>,
    selectedModelId: String,
    availableModels: List<AiModel>,
    enabledModels: List<AiModel>,
    preferredModelName: String,
    refreshing: Boolean,
    claudeModelsFailed: Boolean,
    openCodeModelsFailed: Boolean,
    codexModelsFailed: Boolean,
    dshModelsFailed: Boolean = false,
): AiModel {
    val model = when {
        mode.isAcp -> enabledModels.find { it.id == selectedModelId }
            ?: AiModel(selectedModelId, "选择模型", family = ai.antigem.domain.model.ModelFamily.OTHER, supportsThinking = false)
        mode.isPaseo -> {
            val provider = conversation?.paseoProvider ?: paseoSelection.provider
            val id = selectedModelId.ifBlank {
                paseoSelection.model.orEmpty().takeIf { conversation?.id?.startsWith("paseo-draft:") == true }.orEmpty()
            }
            AiModel(
                id = id.ifBlank { provider.orEmpty() },
                displayName = paseoProviders.firstOrNull { it.id == provider }?.models
                    ?.firstOrNull { it.id == id }?.label
                    ?: id.takeIf(String::isNotBlank)
                    ?: stringResource(R.string.main_ui_choose_model),
                family = ai.antigem.domain.model.ModelFamily.OTHER,
            )
        }
        mode.isClaude || mode.isOpenCode || mode.isCodex || mode.isDsh -> {
            val models = if (mode.isClaude) availableModels else enabledModels
            val matchedModel = models.find { it.id == selectedModelId }
                ?: if (mode.isDsh && selectedModelId.isNotBlank()) {
                    val bareSelected = selectedModelId.substringAfter(':', selectedModelId)
                    models.find { it.id.substringAfter(':', it.id).equals(bareSelected, ignoreCase = true) }
                } else null
            matchedModel ?: run {
                val failed = when {
                    mode.isClaude -> claudeModelsFailed
                    mode.isOpenCode -> openCodeModelsFailed
                    mode.isDsh -> dshModelsFailed
                    else -> codexModelsFailed
                }
                val name = when {
                    refreshing -> stringResource(R.string.main_ui_loading_models)
                    failed && mode.isClaude -> stringResource(R.string.main_ui_models_unavailable)
                    failed -> stringResource(R.string.main_ui_no_models)
                    !mode.isClaude && selectedModelId.isNotBlank() -> when {
                        mode.isOpenCode -> selectedModelId.substringAfter('/')
                        mode.isDsh -> selectedModelId.substringAfter(':')
                        else -> selectedModelId
                    }
                    else -> stringResource(R.string.main_ui_choose_model)
                }
                val fallback = AiModel(selectedModelId.ifBlank { "default" }, name)
                when {
                    mode.isClaude -> fallback.copy(family = ai.antigem.domain.model.ModelFamily.CLAUDE)
                    mode.isCodex || mode.isDsh -> fallback.copy(family = ai.antigem.domain.model.ModelFamily.OTHER)
                    else -> fallback
                }
            }
        }
        else -> AiModel.findInList(enabledModels, selectedModelId, preferredModelName)
    }
    if (!mode.isAgy || mode.isAcp) return model
    val cleanName = model.displayName
        .replace(AGY_MODEL_SUFFIX_REGEX, "")
        .trim()
    return if (cleanName.isNotBlank() && cleanName != model.displayName) model.copy(displayName = cleanName) else model
}

/** Observe and refresh only the focused owner's native command catalog. */
@Composable
private fun rememberChatSlashCommands(
    mode: ChatAgentMode,
    conversation: ai.antigem.domain.model.Conversation?,
    controls: ai.antigem.data.agent.AgentChatControls?,
    listedConversationId: String?,
    agyHubUrl: String,
    hubOnline: Boolean,
    paseoConnected: Boolean,
    viewModel: ChatViewModel,
): List<ai.antigem.data.remote.SlashCommandItem> {
    // Only the focused agent's native command list is needed.
    val commands = when {
        mode.isAcp -> controls?.takeIf { it.conversationId == conversation?.id }?.commands.orEmpty().map { command ->
            ai.antigem.data.remote.SlashCommandItem(
                name = command.label,
                command = "/" + command.id.trimStart('/'),
                description = command.description,
                type = "command",
                argumentHint = command.argumentHint
            )
        }
        mode.isPaseo -> viewModel.paseoBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isClaude -> viewModel.claudeBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isCodex -> viewModel.codexBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isOpenCode -> viewModel.openCodeBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isDsh -> viewModel.dshBackend.slashCommands.collectAsStateWithLifecycle().value
        mode.isAgy -> {
            val agySlashScope = ai.antigem.data.remote.SlashCommandsCache.Scope(
                agyHubUrl,
                cascadeId = listedConversationId.takeIf { conversation?.title != "New Chat" }.orEmpty(),
                workspaceUri = conversation?.workspaceUri.orEmpty().let {
                    if (it.isBlank() || it.startsWith("file://")) it else "file://$it"
                },
                projectId = conversation?.cloudProjectId.orEmpty()
            )
            val agySlashSnapshot by ai.antigem.data.remote.SlashCommandsCache.snapshot.collectAsStateWithLifecycle()
            val agyAccountRevision by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
            LaunchedEffect(agySlashScope, hubOnline, agyAccountRevision.accountRevision, agyAccountRevision.generation) {
                if (hubOnline) {
                    ai.antigem.data.remote.SlashCommandsCache.getCommands(agyHubUrl, scope = agySlashScope)
                }
            }
            agySlashSnapshot.items.takeIf { agySlashSnapshot.scope == agySlashScope }.orEmpty()
        }
        else -> emptyList()
    }

    // the "/" menu follows the open chat's project
    LaunchedEffect(conversation?.id, conversation?.workspaceUri, conversation?.agent, conversation?.paseo, conversation?.paseoProvider, conversation?.modelId, paseoConnected) {
        when {
            mode.isPaseo -> viewModel.paseoBackend.refreshSlashCommands()
            mode.isClaude -> viewModel.claudeBackend.refreshInfoForChat()
            mode.isCodex -> viewModel.codexBackend.refreshSkills(force = false)
            mode.isOpenCode -> viewModel.openCodeBackend.refreshSlashCommands()
            mode.isDsh -> viewModel.dshBackend.refreshSlashCommands()
        }
    }

    return commands
}

private data class FeedInput(
    val messages: List<ChatMessage>,
    val model: String,
    val names: (String) -> String,
    val policy: ai.antigem.domain.model.ChatDisplayPolicy,
    val minimum: Int,
    val planInComposer: Boolean,
)

/** Own the message projection and cache warming for one conversation. */
@Composable
private fun rememberChatFeedItems(convKey: String, input: FeedInput): State<List<ChatFeedItem>> {
    val feedInputs by rememberUpdatedState(
        input
    )
    val feedItems = key(convKey) {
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
                    parser.applyDisplayPolicy(
                        items = items,
                        policy = input.policy,
                        expandedKeys = emptySet(),
                        foldMinimum = input.minimum
                    ).let { displayed ->
                        if (input.planInComposer) withoutCurrentTurnPlans(displayed) else displayed
                    }
                }
            }
        }
    }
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


    return feedItems
}

/** Owns the tail's effects and transient working-row visibility independently of the screen. */
@Composable
private fun rememberChatTailWorkingRow(
    convKey: String,
    messages: List<ChatMessage>,
    activeRunState: ai.antigem.domain.model.AgentRunSnapshot,
    isActivelyRunning: Boolean,
    feedItems: List<ChatFeedItem>,
    pendingNativeInteraction: Boolean,
): Boolean {
    // The working row follows the actual run state; the timeline owns scrolling.
    val lastMsg = messages.lastOrNull()
    val lastToolCalls = lastMsg?.toolCalls.orEmpty()
    val isRunningOrStreaming = if (activeRunState.phase.isTerminal) {
        false
    } else {
        activeRunState.isActive || isActivelyRunning || lastMsg?.isStreaming == true
    }

    // The end of a turn is one step: the working row stays until the reply's footer (tokens, actions) exists, then
    // the footer replaces it in place without a separate scroll animation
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
            tailFinishing = false
        }
    }
    val holdingTail = tailFinishing && lastIsAssistantWithText && !footerShown

    // The Claude Code-style working row: under the reply for as long as the agent works, but not while it waits for
    // the user (an approval or a question)
    val waitingForUser = activeRunState.phase in setOf(
        ai.antigem.domain.model.AgentRunPhase.WAITING_APPROVAL,
        ai.antigem.domain.model.AgentRunPhase.WAITING_INPUT
    ) || pendingNativeInteraction ||
        lastToolCalls.any { it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE" }
    val showActive = isRunningOrStreaming
    val showFinishing = holdingTail && !footerShown &&
        (!activeRunState.phase.isTerminal || activeRunState.phase == ai.antigem.domain.model.AgentRunPhase.COMPLETED)
    return (showActive || showFinishing) && !waitingForUser
}

/** Single-source route payload for opening SettingsDialog from ChatScreen. */
private data class ChatSettingsRequest(
    val section: ai.antigem.ui.settings.SettingsSection? = null,
    val agyUseAcp: Boolean? = null,
    val agyConfigRuntimeId: String? = null,
    val agyConfigWorkspace: String? = null,
    val claudePage: ai.antigem.ui.claude.ClaudeSettingsPage? = null,
    val openCodePage: ai.antigem.ui.opencode.OpenCodeSettingsPage? = null,
    val codexPage: ai.antigem.ui.codex.CodexSettingsPage? = null,
    val dshPage: ai.antigem.ui.dsh.DshSettingsPage? = null,
    val codexMcpThreadId: String? = null,
    val claudeMcpConversation: ai.antigem.domain.model.Conversation? = null,
    val openCodeMcpConversation: ai.antigem.domain.model.Conversation? = null,
)

@Composable
private fun agyAcpStatusEntry(
    account: ai.antigem.data.agent.acp.AcpChatBackend.AgyAcpAccount?,
    overview: Boolean,
    signingIn: Boolean = false,
    onSignIn: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
): ai.antigem.ui.agents.AgentStatusEntry {
    val ready = account?.verifiedSession == true || account?.state == "authenticated"
    val signedOut = account?.state == "unauthenticated"
    val action = when {
        signingIn -> null
        signedOut && onSignIn != null -> ai.antigem.ui.agents.AgentStatusAction("重新登录", onSignIn)
        onOpenSettings != null -> ai.antigem.ui.agents.AgentStatusAction("AGY 账号", onOpenSettings)
        else -> null
    }
    return ai.antigem.ui.agents.AgentStatusEntry(
        agent = AgentKind.AGY,
        label = if (overview) {
            when {
                signingIn -> "ACP · 登录中"
                ready -> "ACP · 已登录"
                signedOut -> "ACP · 未登录"
                else -> "ACP · 待验证"
            }
        } else {
            when {
                signingIn -> "请在浏览器中完成 Google 授权"
                ready -> "ACP 已登录"
                signedOut -> "需要登录"
                else -> "ACP 待验证"
            }
        },
        color = if (ready) AppColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
        detail = if (overview) null else account?.email ?: "官方 AGY ACP",
        action = action,
        pending = signingIn,
        isReady = ready,
        isSignedOut = signedOut,
    )
}

@Stable
private class ChatAgentStatuses(
    val runtimeSelection: ai.antigem.data.local.RuntimeEnvironment,
    val enabledAgents: Set<AgentKind>,
    val hasChosenAgents: Boolean,
    val isApplyingAgents: Boolean,
    val serverRestarting: Boolean,
    val rustRestarting: Boolean,
    val currentRestarting: Boolean,
    val nativeCodex: Boolean,
    val nativeOpenCode: Boolean,
    val selectedAgyAcpMode: Boolean,
    val isAgyAcpChat: Boolean,
    val agyNotInstalled: Boolean,
    val agyAuthInfo: ai.antigem.data.remote.AgyHubClient.AgyAuthInfo,
    val observedAgyAcpAccount: ai.antigem.data.agent.acp.AcpChatBackend.AgyAcpAccount?,
    val agyAcpSessionRuntimeId: String?,
    val agyAcpAccount: ai.antigem.data.agent.acp.AcpChatBackend.AgyAcpAccount?,
    val agyHubEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val agyEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val claudeEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val claudeSessionEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val openCodeEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val codexEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val codexSessionEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val dshEntry: ai.antigem.ui.agents.AgentStatusEntry? = null,
    val dshRuntimeStatus: ai.antigem.data.local.DshLocalRuntime.Status = ai.antigem.data.local.DshLocalRuntime.Status(),
    val dshAccountState: ai.antigem.data.agent.dsh.DshAccountManager.State = ai.antigem.data.agent.dsh.DshAccountManager.State(),
    val dshConnected: Boolean = false,
    val dshModelsFailed: Boolean = false,
    val dshPendingApprovals: List<ai.antigem.protocol.dsh.DshApprovalRequest> = emptyList(),
    val dshPendingQuestions: List<ai.antigem.protocol.dsh.DshUserQuestionRequest> = emptyList(),
    val agentEntries: List<ai.antigem.ui.agents.AgentStatusEntry>,
    val claudeStartup: String?,
    val claudeModelsFailed: Boolean,
    val claudeState: ai.antigem.data.agent.claude.ClaudeStatus,
    val claudeOwnerState: ai.antigem.data.agent.claude.ClaudeStatus,
    val claudeChatState: ai.antigem.data.agent.claude.ClaudeStatus,
    val claudeStatus: ai.antigem.data.agent.claude.ClaudeCliStatus?,
    val claudePending: List<ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission>,
    val openCodeState: ai.antigem.data.agent.opencode.OpenCodeState,
    val openCodeChatState: ai.antigem.data.agent.opencode.OpenCodeState,
    val openCodeStatus: ai.antigem.data.agent.opencode.OpenCodeStatus?,
    val openCodeModelsFailed: Boolean,
    val openCodePending: List<ai.antigem.data.agent.opencode.OpenCodeTranscript.Permission>,
    val codexState: ai.antigem.data.agent.codex.CodexState,
    val codexEffectiveState: ai.antigem.data.agent.codex.CodexState,
    val codexStatus: ai.antigem.data.agent.codex.CodexStatus?,
    val codexAccount: ai.antigem.data.agent.codex.CodexAccount?,
    val codexModelsFailed: Boolean,
    val codexPending: List<ai.antigem.data.agent.codex.CodexPending>,
    val openClaudeChatLogin: () -> Unit,
    val openClaudeSettings: (ai.antigem.ui.claude.ClaudeSettingsPage) -> Unit,
    val localRuntimeEntry: ai.antigem.ui.agents.AgentStatusEntry? = null,
) {
    val openClaudeSetup: () -> Unit = { openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) }

    fun engineStatus(mode: ChatAgentMode): ai.antigem.ui.agents.AgentStatusEntry? = when {
        localRuntimeEntry != null -> localRuntimeEntry
        isAgyAcpChat && agyAcpAccount?.state == "unauthenticated" -> agyEntry
        mode.isAgy -> agyEntry
        mode.isClaude -> claudeSessionEntry?.takeUnless { claudeChatState != claudeOwnerState && !serverRestarting }
        mode.isOpenCode -> openCodeEntry
        mode.isCodex -> codexSessionEntry
        mode.isDsh -> dshEntry
        else -> null
    }
}

@Composable
private fun rememberChatAgentStatuses(
    viewModel: ChatViewModel,
    currentConv: ai.antigem.domain.model.Conversation?,
    mode: ChatAgentMode,
    selectedModelId: String,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    isInitialGracePeriod: Boolean,
    isVisible: Boolean,
    onOpenSettings: (ChatSettingsRequest) -> Unit,
    onShowClaudeLogin: () -> Unit,
    onResetNativeChildren: () -> Unit,
): ChatAgentStatuses {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend
    val claudeBackend = viewModel.claudeBackend
    val dshBackend = viewModel.dshBackend

    val openCodePending = if (mode.isOpenCode) openCodeBackend.pendingPermissions.collectAsStateWithLifecycle().value else emptyList()
    val openCodeState by openCodeBackend.state.collectAsStateWithLifecycle()
    val openCodeStatus by openCodeBackend.status.collectAsStateWithLifecycle()
    val openCodeModelsError = if (mode.isOpenCode) openCodeBackend.chatModelsError.collectAsStateWithLifecycle().value else null
    val codexPending = if (mode.isCodex) codexBackend.pendingApprovals.collectAsStateWithLifecycle().value else emptyList()
    val codexState by codexBackend.state.collectAsStateWithLifecycle()
    val codexStatus by codexBackend.status.collectAsStateWithLifecycle()
    val codexAccount by codexBackend.account.collectAsStateWithLifecycle()
    val codexModelsError = if (mode.isCodex) codexBackend.modelsError.collectAsStateWithLifecycle().value else null
    val focusedCodexAccount = if (mode.isCodex) codexBackend.focusedNativeAccount.collectAsStateWithLifecycle().value else null
    val runtimeSelection by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val codexOwner = currentConv?.id?.takeIf { mode.isCodex }?.let(codexBackend::nativeRuntimeId)
    val codexInSelectedRuntime = codexOwner == runtimeSelection.id
    val focusedCodexSnapshot = focusedCodexAccount?.takeIf { it.first == currentConv?.id }?.second
    val scopedCodexState = if (codexInSelectedRuntime) codexState else focusedCodexSnapshot?.state
    val scopedCodexAccount = if (codexInSelectedRuntime) codexAccount else focusedCodexSnapshot?.account

    val dshRuntimeStatus by dshBackend.runtimeStatus.collectAsStateWithLifecycle()
    val dshAccountState by dshBackend.accountState.collectAsStateWithLifecycle()
    val dshConnected by dshBackend.connected.collectAsStateWithLifecycle()
    val dshError by dshBackend.conversationError.collectAsStateWithLifecycle()
    val dshPendingApprovals = if (mode.isDsh) dshBackend.pendingApprovals.collectAsStateWithLifecycle().value else emptyList()
    val dshPendingQuestions = if (mode.isDsh) dshBackend.pendingQuestions.collectAsStateWithLifecycle().value else emptyList()

    LaunchedEffect(currentConv?.id, mode.isCodex, mode.isOpenCode, mode.isDsh, runtimeSelection.id) {
        if (mode.isCodex) codexBackend.refreshModels()
        if (mode.isOpenCode) openCodeBackend.refreshChatModels()
        if (mode.isDsh) {
            val phase = dshBackend.runtimeStatus.value.phase
            if (!dshBackend.connected.value &&
                phase != ai.antigem.data.local.DshLocalRuntime.Phase.STARTING &&
                phase != ai.antigem.data.local.DshLocalRuntime.Phase.RUNNING
            ) {
                dshBackend.probeLocalEngine()
            }
            if (!dshBackend.connected.value || dshBackend.availableModels.value.isEmpty()) dshBackend.refreshModels()
        }
    }
    var scopedOpenCodeState by remember(currentConv?.id) {
        mutableStateOf<ai.antigem.data.agent.opencode.OpenCodeState?>(null)
    }
    LaunchedEffect(isVisible, currentConv?.id, mode.isCodex, mode.isOpenCode, lifecycleOwner, runtimeSelection.id) {
        if (!isVisible) return@LaunchedEffect
        val id = currentConv?.id ?: return@LaunchedEffect
        if (!mode.isCodex && !mode.isOpenCode) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (mode.isCodex) launch {
                ai.antigem.data.local.RustCodexRuntime.bindingRevision.collectLatest {
                    while (true) {
                        if (codexBackend.nativeRuntimeId(id)?.let { it != runtimeSelection.id } == true)
                            codexBackend.refreshFocusedNativeAccount(id)
                        delay(30_000)
                    }
                }
            }
            if (mode.isOpenCode) launch {
                ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision.collectLatest {
                    while (true) {
                        scopedOpenCodeState = if (openCodeBackend.nativeRuntimeId(id) == runtimeSelection.id)
                            null else openCodeBackend.nativeSessionState(id)
                        delay(30_000)
                    }
                }
            }
        }
    }
    val openCodeChatState = if (mode.isOpenCode) scopedOpenCodeState ?: openCodeState else openCodeState

    val claudePending = if (mode.isClaude) claudeBackend.pendingPermissions.collectAsStateWithLifecycle().value else emptyList()
    val claudeStatus by viewModel.claudeAccount.status.collectAsStateWithLifecycle()
    val claudeStartup by claudeBackend.startupStatus.collectAsStateWithLifecycle()
    val claudeModelsError = if (mode.isClaude) claudeBackend.modelsError.collectAsStateWithLifecycle().value else null
    val claudeState by viewModel.claudeAccount.state.collectAsStateWithLifecycle()
    val claudeNativeAccount = if (mode.isClaude) viewModel.claudeAccount.sessionAccount.collectAsStateWithLifecycle().value else null
    val claudeStatusError by viewModel.claudeAccount.statusError.collectAsStateWithLifecycle()
    val claudeNeedsLogin = if (mode.isClaude) claudeBackend.needsLogin.collectAsStateWithLifecycle().value else false
    val claudeSessionOwner = currentConv?.id?.takeIf { mode.isClaude }?.let(claudeBackend::nativeRuntimeId)
    val claudeBound = mode.isClaude && currentConv?.id?.let(claudeBackend::requiresNativeAccount) == true
    val claudeSessionAccount = claudeNativeAccount?.takeIf { it.sessionId == currentConv?.id && it.runtimeId == claudeSessionOwner }
    val claudeOwnerState = if (claudeBound) claudeSessionAccount?.state
        ?: if (claudeSessionOwner == null) ai.antigem.data.agent.claude.ClaudeStatus.ERROR else ai.antigem.data.agent.claude.ClaudeStatus.CHECKING
        else claudeState
    val claudeChatState = if (
        ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(selectedModelId).isNotEmpty() &&
        (claudeOwnerState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT || claudeOwnerState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNING_IN)
    ) ai.antigem.data.agent.claude.ClaudeStatus.READY else claudeOwnerState
    val claudeForeignRuntime = claudeBound && claudeSessionOwner != runtimeSelection.id
    val openClaudeChatLogin = {
        if (claudeForeignRuntime) AppToastHelper.showToast(
            "请在此会话所属运行环境的 Claude 账户设置中登录：${claudeSessionOwner ?: "未知环境"}",
            ChatToastType.INFO
        ) else onShowClaudeLogin()
    }
    LaunchedEffect(claudeNeedsLogin, claudeChatState, claudeForeignRuntime) {
        if (claudeNeedsLogin && mode.isClaude && claudeChatState == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT) openClaudeChatLogin()
    }
    val openClaudeSettings: (ai.antigem.ui.claude.ClaudeSettingsPage) -> Unit = { page ->
        onOpenSettings(ChatSettingsRequest(claudePage = page))
    }

    val agyAuthInfo by viewModel.agyAuthInfo.collectAsStateWithLifecycle()
    val isAuthBusy by viewModel.isAuthBusy.collectAsStateWithLifecycle()
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    val hasChosenAgents by viewModel.hasChosenAgents.collectAsStateWithLifecycle()
    val isApplyingAgents by viewModel.isApplyingAgents.collectAsStateWithLifecycle()
    val serverStatus by ai.antigem.data.local.LocalServerManager.status.collectAsStateWithLifecycle()
    val rustHostStatus by ai.antigem.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val agyCliInfo by ai.antigem.data.remote.BridgeInfo.agyCli.collectAsStateWithLifecycle()
    val agyNotInstalled = ai.antigem.ui.agents.agyNotInstalled(systemConnectionState, agyCliInfo)

    val serverRestarting = serverStatus is ai.antigem.data.local.LocalServerStatus.Starting ||
        serverStatus is ai.antigem.data.local.LocalServerStatus.Stopping
    val rustRestarting = rustHostStatus is ai.antigem.data.local.LocalServerStatus.Starting ||
        rustHostStatus is ai.antigem.data.local.LocalServerStatus.Stopping
    val nativeCodex = ai.antigem.data.local.RustCodexRuntime.managesLocal(context)
    val nativeOpenCode = ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(context)
    val currentRestarting = when {
        mode.isAcp -> false
        (mode.isCodex && nativeCodex) || (mode.isOpenCode && nativeOpenCode) -> rustRestarting
        else -> serverRestarting
    }
    val restartLocalServer = {
        AppToastHelper.showToast(
            if (AuthPreferences.currentRemoteMode) context.getString(R.string.main_ui_restarting_the_server_over_ssh)
            else context.getString(R.string.main_ui_restarting_the_local_server),
            ChatToastType.INFO
        )
        ai.antigem.data.local.LocalServerManager.restartServer(context)
    }

    val selectedAgyAcpMode = !AuthPreferences.currentRemoteMode &&
        ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp"
    val agyAcpMode = !AuthPreferences.currentRemoteMode &&
        (currentConv?.acpProvider == "agy" || selectedAgyAcpMode)
    val observedAgyAcpAccount by viewModel.acpBackend.agyAcpAccount.collectAsStateWithLifecycle()
    val focusedAgyAcpAccount by viewModel.focusedAgyAcpAccount.collectAsStateWithLifecycle()
    val agyAcpLoginUrl by viewModel.acpBackend.agyLoginUrl.collectAsStateWithLifecycle()
    var agyAcpSigningIn by remember { mutableStateOf(false) }
    val agyAcpLoginScope = rememberCoroutineScope()
    LaunchedEffect(agyAcpSigningIn, agyAcpLoginUrl) {
        val url = agyAcpLoginUrl?.takeIf { agyAcpSigningIn && it.isNotBlank() } ?: return@LaunchedEffect
        ai.antigem.ui.components.openAgentSignInBrowser(context, url)
    }
    val startAgyAcpSignIn: () -> Unit = {
        if (!agyAcpSigningIn) {
            agyAcpSigningIn = true
            agyAcpLoginScope.launch {
                try {
                    viewModel.acpBackend.signInAgy()
                    currentConv?.id?.let(viewModel.acpBackend::ensureConnected)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AppToastHelper.showToast(failure.message ?: "AGY 登录失败，请重试", ChatToastType.ERROR)
                } finally {
                    agyAcpSigningIn = false
                }
            }
        }
    }
    val isAgyAcpChat = currentConv?.acpProvider == "agy"
    val agyAcpSessionAccount = focusedAgyAcpAccount?.takeIf { isAgyAcpChat && it.first == currentConv?.id }
    val agyAcpSessionRuntimeId = agyAcpSessionAccount?.second
    val agyAcpAccount = if (isAgyAcpChat) {
        agyAcpSessionAccount?.third
            ?: observedAgyAcpAccount?.takeIf { it.runtimeId == agyAcpSessionRuntimeId }
    } else observedAgyAcpAccount?.takeIf { it.runtimeId == runtimeSelection.id }
    LaunchedEffect(currentConv?.id, agyAcpSessionRuntimeId, agyAcpAccount?.email) {
        onResetNativeChildren()
    }
    val shouldPrepareAgyAcp = agyAcpMode && (isAgyAcpChat || AgentKind.AGY in enabledAgents)
    LaunchedEffect(shouldPrepareAgyAcp, runtimeSelection.id, runtimeSelection.isInstalled,
        currentConv?.id, observedAgyAcpAccount?.state) {
        if (!shouldPrepareAgyAcp) return@LaunchedEffect
        val selection = currentConv?.takeIf {
            isAgyAcpChat && agyAcpSessionRuntimeId == runtimeSelection.id
        }?.workingDirectory.orEmpty()
        viewModel.acpBackend.prepareAgyConnection(selection)
        if (isAgyAcpChat && currentConv?.sessionId?.isNotBlank() == true &&
            observedAgyAcpAccount?.state == "authenticated" &&
            observedAgyAcpAccount?.runtimeId == agyAcpSessionRuntimeId) {
            currentConv?.id?.let(viewModel.acpBackend::ensureConnected)
        }
    }

    val showAgyStatus = mode.isAgy || AgentKind.AGY in enabledAgents
    val agyHubEntry = if (showAgyStatus) {
        ai.antigem.ui.agents.agyStatusEntry(
            state = systemConnectionState,
            authInfo = agyAuthInfo,
            isAuthBusy = isAuthBusy,
            inStartupGrace = isInitialGracePeriod,
            serverRestarting = serverRestarting,
            onSignIn = { viewModel.loginToAgyHub() },
            onCheckAuth = { viewModel.checkAgyAuthStatus(userInitiated = true) },
            onRetry = {
                AppToastHelper.showToast(context.getString(R.string.main_ui_reconnecting_to_antigravity), ChatToastType.INFO)
                viewModel.retryConnections()
            },
            onRestartServer = restartLocalServer,
            notInstalled = agyNotInstalled,
            onInstall = {
                ai.antigem.data.remote.BridgeInfo.installAgy()
                onOpenSettings(ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGY_CLI))
            },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGY_CLI))
            }
        )
    } else null
    val agyEntry = if (showAgyStatus) {
        if (isAgyAcpChat || (agyAcpMode && !(mode.isAgy && currentConv?.sessionId?.isNotBlank() == true))) {
            agyAcpStatusEntry(
                account = agyAcpAccount,
                overview = false,
                signingIn = agyAcpSigningIn,
                onSignIn = startAgyAcpSignIn,
                onOpenSettings = {
                    onOpenSettings(ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGY_CLI))
                },
            )
        } else agyHubEntry
    } else null
    val claudeEntry = if (mode.isClaude || AgentKind.CLAUDE in enabledAgents) {
        ai.antigem.ui.agents.claudeStatusEntry(
            state = claudeState,
            status = claudeStatus,
            error = claudeStatusError,
            serverRestarting = serverRestarting,
            onSignIn = onShowClaudeLogin,
            onSetup = { openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) },
            onRestartServer = restartLocalServer,
            onRetry = {
                AppToastHelper.showToast(context.getString(R.string.main_ui_checking_claude_code), ChatToastType.INFO)
                viewModel.claudeAccount.refreshStatus()
            }
        )
    } else null
    val claudeSessionEntry = if (claudeBound) ai.antigem.ui.agents.claudeStatusEntry(
        state = claudeChatState, status = claudeSessionAccount?.status,
        error = claudeSessionAccount?.error ?: if (claudeSessionOwner == null) "会话所属运行环境无法确认" else null,
        serverRestarting = false,
        onSignIn = openClaudeChatLogin, onSetup = openClaudeChatLogin,
        onRestartServer = { viewModel.refreshClaudeChatAccount() }, onRetry = { viewModel.refreshClaudeChatAccount() }
    ) else claudeEntry
    val openCodeEntry = if (mode.isOpenCode || AgentKind.OPENCODE in enabledAgents) {
        ai.antigem.ui.agents.openCodeStatusEntry(
            state = openCodeChatState,
            status = openCodeStatus,
            serverRestarting = if (nativeOpenCode) rustRestarting else serverRestarting,
            onSetup = {
                openCodeBackend.startCliJob("install")
                onOpenSettings(ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER))
            },
            onRestartServer = {
                if (nativeOpenCode) openCodeBackend.restartServer { error ->
                    error?.let { AppToastHelper.showToast(it, ChatToastType.INFO) }
                } else restartLocalServer()
            },
            onRetry = { openCodeBackend.retryConnections() },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER))
            }
        )
    } else null
    val codexEntry = if (mode.isCodex || AgentKind.CODEX in enabledAgents) {
        ai.antigem.ui.agents.codexStatusEntry(
            state = codexState,
            status = codexStatus,
            account = codexAccount,
            serverRestarting = if (nativeCodex) rustRestarting else serverRestarting,
            onSetup = {
                codexBackend.startCliJob("install")
                onOpenSettings(ChatSettingsRequest(codexPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT))
            },
            onSignIn = {
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE,
                    codexPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                ))
            },
            onRestartServer = {
                if (nativeCodex) codexBackend.restartServer { error ->
                    error?.let { AppToastHelper.showToast(it, ChatToastType.INFO) }
                } else restartLocalServer()
            },
            onRetry = { codexBackend.retryConnections() },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE,
                    codexPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                ))
            }
        )
    } else null
    val openCodexAccountSettings = {
        onOpenSettings(ChatSettingsRequest(
            section = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE,
            codexPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
        ))
    }
    val codexSessionEntry = if (codexOwner != null && !codexInSelectedRuntime) {
        val state = scopedCodexState ?: ai.antigem.data.agent.codex.CodexState.CHECKING
        ai.antigem.ui.agents.codexStatusEntry(
            state = state,
            status = null,
            account = scopedCodexAccount,
            serverRestarting = false,
            onSetup = openCodexAccountSettings,
            onSignIn = openCodexAccountSettings,
            onRestartServer = { codexBackend.retryConnections() },
            onRetry = { codexBackend.retryConnections() },
            onOpenSettings = openCodexAccountSettings
        )
    } else codexEntry
    val linuxInstallStates by ai.antigem.data.local.LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val activeLinuxInstall = linuxInstallStates.values.firstOrNull { it.phase.busy }
    val isLocalRuntimeMissing = !AuthPreferences.currentRemoteMode &&
        currentConv?.isCloud != true &&
        !mode.isPaseo &&
        !runtimeSelection.isInstalled
    val openDshAccountSettings = {
        onOpenSettings(ChatSettingsRequest(
            section = ai.antigem.ui.settings.SettingsSection.DSH_PAGE,
            dshPage = ai.antigem.ui.dsh.DshSettingsPage.ACCOUNT
        ))
    }
    val openDshServerSettings = {
        onOpenSettings(ChatSettingsRequest(
            section = ai.antigem.ui.settings.SettingsSection.DSH_PAGE,
            dshPage = ai.antigem.ui.dsh.DshSettingsPage.SERVER
        ))
    }
    val dshEntry = if (mode.isDsh || AgentKind.DSH in enabledAgents) {
        ai.antigem.ui.agents.dshStatusEntry(
            runtimeStatus = dshRuntimeStatus,
            accountState = dshAccountState,
            connected = dshConnected,
            error = dshError,
            onSignIn = openDshAccountSettings,
            onSetup = openDshAccountSettings,
            onStart = { dshBackend.start(autoInstallIfMissing = true) },
            onRetry = { dshBackend.retryConnections() },
            onOpenSettings = openDshServerSettings
        )
    } else null
    val localRuntimeEntry = if (isLocalRuntimeMissing) {
        val currentAgent = currentConv?.agent ?: when {
            mode.isClaude -> AgentKind.CLAUDE
            mode.isOpenCode -> AgentKind.OPENCODE
            mode.isCodex -> AgentKind.CODEX
            mode.isDsh -> AgentKind.DSH
            else -> AgentKind.AGY
        }
        val agentName = when (currentAgent) {
            AgentKind.CLAUDE -> "Claude"
            AgentKind.CODEX -> "Codex"
            AgentKind.OPENCODE -> "OpenCode"
            AgentKind.AGY -> ai.antigem.domain.model.AgentNames.chat(AgentKind.AGY)
            AgentKind.DSH -> ai.antigem.domain.model.AgentNames.chat(AgentKind.DSH)
        }
        val installing = activeLinuxInstall != null
        val percent = activeLinuxInstall?.percent?.takeIf { it > 0 }
        val openRuntimeSetup = {
            onOpenSettings(ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.SERVERS))
        }
        ai.antigem.ui.agents.AgentStatusEntry(
            agent = currentAgent,
            label = if (installing) "正在安装运行环境" else "尚未安装运行环境",
            color = if (installing) MaterialTheme.colorScheme.onSurfaceVariant else AppColors.warning,
            detail = if (installing) {
                percent?.let { "正在下载并初始化内置 Linux 运行环境（$it%）…" } ?: "正在下载并初始化内置 Linux 运行环境…"
            } else {
                "本地使用 $agentName 需要先安装内置 Linux 运行环境，或切换到远程服务器。"
            },
            action = ai.antigem.ui.agents.AgentStatusAction(
                if (installing) "查看安装进度" else "安装运行环境",
                openRuntimeSetup
            ),
            pending = installing,
            isReady = false,
            secondaryAction = if (installing) null else ai.antigem.ui.agents.AgentStatusAction("连接远程服务器", openRuntimeSetup)
        )
    } else null
    val agentEntries = listOfNotNull(agyEntry, claudeEntry, openCodeEntry, codexSessionEntry, dshEntry)
        .filter { it.agent in enabledAgents }

    return ChatAgentStatuses(
        runtimeSelection = runtimeSelection,
        enabledAgents = enabledAgents,
        hasChosenAgents = hasChosenAgents,
        isApplyingAgents = isApplyingAgents,
        serverRestarting = serverRestarting,
        rustRestarting = rustRestarting,
        currentRestarting = currentRestarting,
        nativeCodex = nativeCodex,
        nativeOpenCode = nativeOpenCode,
        selectedAgyAcpMode = selectedAgyAcpMode,
        isAgyAcpChat = isAgyAcpChat,
        agyNotInstalled = agyNotInstalled,
        agyAuthInfo = agyAuthInfo,
        observedAgyAcpAccount = observedAgyAcpAccount,
        agyAcpSessionRuntimeId = agyAcpSessionRuntimeId,
        agyAcpAccount = agyAcpAccount,
        agyHubEntry = agyHubEntry,
        agyEntry = agyEntry,
        claudeEntry = claudeEntry,
        claudeSessionEntry = claudeSessionEntry,
        openCodeEntry = openCodeEntry,
        codexEntry = codexEntry,
        codexSessionEntry = codexSessionEntry,
        dshEntry = dshEntry,
        dshRuntimeStatus = dshRuntimeStatus,
        dshAccountState = dshAccountState,
        dshConnected = dshConnected,
        dshModelsFailed = !dshError.isNullOrBlank(),
        dshPendingApprovals = dshPendingApprovals,
        dshPendingQuestions = dshPendingQuestions,
        agentEntries = agentEntries,
        claudeStartup = claudeStartup,
        claudeModelsFailed = claudeModelsError != null,
        claudeState = claudeState,
        claudeOwnerState = claudeOwnerState,
        claudeChatState = claudeChatState,
        claudeStatus = claudeStatus,
        claudePending = claudePending,
        openCodeState = openCodeState,
        openCodeChatState = openCodeChatState,
        openCodeStatus = openCodeStatus,
        openCodeModelsFailed = openCodeModelsError != null,
        openCodePending = openCodePending,
        codexState = codexState,
        codexEffectiveState = if (mode.isCodex) scopedCodexState ?: codexState else codexState,
        codexStatus = codexStatus,
        codexAccount = codexAccount,
        codexModelsFailed = codexModelsError != null,
        codexPending = codexPending,
        openClaudeChatLogin = openClaudeChatLogin,
        openClaudeSettings = openClaudeSettings,
        localRuntimeEntry = localRuntimeEntry,
    )
}

@Stable
private class ChatDraftState(
    val activeConversationKey: String,
    val inputState: TextFieldState,
    val slashTrigger: SlashTrigger?,
    val mentionTrigger: MentionTrigger?,
)

@Composable
private fun rememberChatDraftState(
    viewModel: ChatViewModel,
    conversationId: String?,
): ChatDraftState {
    val lifecycleOwner = LocalLifecycleOwner.current
    var activeConversationKey by remember { mutableStateOf(conversationId ?: "new") }
    val inputState = remember {
        viewModel.getDraft(conversationId ?: "new").let { TextFieldState(it.text, it.selection) }
    }
    LaunchedEffect(conversationId) {
        val newKey = conversationId ?: "new"
        if (newKey != activeConversationKey) {
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
            val draft = viewModel.getDraft(newKey)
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
    DisposableEffect(lifecycleOwner, inputState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
        }
    }
    val runHandoff by ai.antigem.data.run.RunPanel.chatHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(runHandoff) {
        val text = runHandoff ?: return@LaunchedEffect
        val current = inputState.text.toString()
        inputState.setTextAndPlaceCursorAtEnd(if (current.isBlank()) text else current.trimEnd() + "\n\n" + text)
        ai.antigem.data.run.RunPanel.chatHandoff.value = null
    }
    val slashTrigger by remember { derivedStateOf { findSlashTrigger(inputState.text) } }
    val mentionTrigger by remember {
        derivedStateOf {
            val text = inputState.text
            val index = text.lastIndexOf('@')
            if (index >= 0 && !text.subSequence(index + 1, text.length).contains(' ')) {
                MentionTrigger(index, text.subSequence(index + 1, text.length).toString())
            } else null
        }
    }
    return ChatDraftState(activeConversationKey, inputState, slashTrigger, mentionTrigger)
}

@Stable
private class ChatAttachmentActions(
    val pickerLauncher: androidx.activity.compose.ManagedActivityResultLauncher<String, List<Uri>>,
    val onTakePhotoClick: () -> Unit,
)

@Composable
private fun rememberChatAttachmentActions(viewModel: ChatViewModel): ChatAttachmentActions {
    val context = LocalContext.current
    val attachmentPickerLauncher = rememberLauncherForActivityResult(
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
            tempCameraUri?.let { uri -> viewModel.addAttachmentsFromUris(listOf(uri), context) }
        }
    }
    val launchCamera: () -> Unit = {
        try {
            val photoFile = File.createTempFile("camera_", ".jpg", context.cacheDir)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
            tempCameraUri = uri
            cameraPhotoLauncher.launch(uri)
        } catch (e: Exception) {
            Log.e("ChatScreen", "Failed to launch camera", e)
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { launchCamera() }
    val onTakePhotoClick: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCamera()
        } else {
            cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }
    return ChatAttachmentActions(attachmentPickerLauncher, onTakePhotoClick)
}

@Stable
private class ChatListScrollState(
    val listState: LazyListState,
    val emptyScrollState: androidx.compose.foundation.ScrollState,
    val chatInputFocusRequester: androidx.compose.ui.focus.FocusRequester,
    val isAtBottom: Boolean,
    val showScrollButton: Boolean,
    val shouldAutoScroll: Boolean,
    val isUserDragging: Boolean,
    val onResumeFollowTail: () -> Unit,
    val onPauseFollowTail: () -> Unit,
    val onUserSentMessage: () -> Unit,
)

@Composable
private fun rememberChatListScrollState(
    convKey: String,
    feedItems: List<ChatFeedItem>,
): ChatListScrollState {
    val focusManager = LocalFocusManager.current
    val hasFeedItems = feedItems.isNotEmpty()
    val initialSavedPos = remember(convKey) { ConversationScrollCache.get(convKey) }
    // Keep the same scroll state while the asynchronous feed is prepared. The first real
    // layout clamps a restored index; the timeline owns any subsequent tail positioning.
    val listState = remember(convKey) {
        LazyListState(
            firstVisibleItemIndex = initialSavedPos?.index?.coerceAtLeast(0) ?: 0,
            firstVisibleItemScrollOffset = initialSavedPos?.offset?.coerceAtLeast(0) ?: 0
        )
    }
    val isAtBottom by remember(listState) {
        derivedStateOf { listState.layoutInfo.totalItemsCount > 0 && !listState.canScrollForward }
    }
    var showScrollButton by remember(convKey) { mutableStateOf(false) }
    var shouldAutoScroll by remember(convKey) { mutableStateOf(initialSavedPos?.isNearBottom ?: true) }
    var isUserDragging by remember(convKey) { mutableStateOf(false) }
    var pendingSendFeed by remember(convKey) {
        mutableStateOf<List<ChatFeedItem>?>(null, referentialEqualityPolicy())
    }
    val latestFeed by rememberUpdatedState(feedItems)
    LaunchedEffect(feedItems) {
        if (pendingSendFeed !== feedItems) pendingSendFeed = null
    }

    val focusCoordinator = ai.antigem.ui.components.LocalAppFocusCoordinator.current
    val chatInputFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    val emptyScrollState = rememberScrollState()

    DisposableEffect(focusCoordinator) {
        focusCoordinator.registerScreen(
            mode = ai.antigem.AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = { runCatching { chatInputFocusRequester.requestFocus(); true }.getOrDefault(false) },
            onClearFocus = { focusManager.clearFocus(force = true) }
        )
        onDispose { focusCoordinator.unregisterScreen(ai.antigem.AppViewMode.CHAT) }
    }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                    shouldAutoScroll = false
                    pendingSendFeed = null
                    showScrollButton = true
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> isUserDragging = false
            }
        }
    }
    // Do not resume while a drag or its fling is still moving the viewport.
    LaunchedEffect(isAtBottom, isUserDragging, listState.isScrollInProgress) {
        if (isAtBottom && !isUserDragging && !listState.isScrollInProgress) {
            shouldAutoScroll = true
            showScrollButton = false
        }
    }
    LaunchedEffect(listState.isScrollInProgress, isUserDragging, showScrollButton) {
        if (!listState.isScrollInProgress && !isUserDragging && showScrollButton) {
            delay(4000)
            showScrollButton = false
        }
    }
    DisposableEffect(convKey, listState, hasFeedItems) {
        onDispose {
            if (convKey != "empty") saveVisibleConversationScroll(convKey, hasFeedItems, listState, isAtBottom)
        }
    }
    return ChatListScrollState(
        listState = listState,
        emptyScrollState = emptyScrollState,
        chatInputFocusRequester = chatInputFocusRequester,
        isAtBottom = isAtBottom,
        showScrollButton = showScrollButton,
        shouldAutoScroll = shouldAutoScroll && pendingSendFeed !== feedItems,
        isUserDragging = isUserDragging,
        onResumeFollowTail = {
            pendingSendFeed = null
            shouldAutoScroll = true
            showScrollButton = false
        },
        onPauseFollowTail = {
            pendingSendFeed = null
            shouldAutoScroll = false
            showScrollButton = false
        },
        // When sending from history, wait for the projected message rather than jumping
        // to the old tail first. Already-following and empty chats need no extra request.
        onUserSentMessage = {
            if (!shouldAutoScroll && latestFeed.isNotEmpty()) pendingSendFeed = latestFeed
            shouldAutoScroll = true
            showScrollButton = false
        },
    )
}

@Stable
private class ChatLinkHandlers(
    val fileLinkOpener: ai.antigem.ui.files.FileLinkOpener,
    val fileLinkHandler: FileLinkHandler,
    val safeUriHandler: androidx.compose.ui.platform.UriHandler,
)

@Composable
private fun rememberChatLinkHandlers(
    viewModel: ChatViewModel,
    conversations: List<ai.antigem.domain.model.Conversation>,
    currentConv: ai.antigem.domain.model.Conversation?,
    drawerState: DrawerState,
    listState: LazyListState,
    feedSize: Int,
    isAtBottom: Boolean,
    conversationBackStack: MutableList<String>,
    saveCurrentScroll: () -> Unit,
    onNavigateToIde: () -> Unit,
    onNavigateToFiles: (() -> Unit)?,
    onPreviewMarkdown: (Pair<String, String>) -> Unit,
    onShowFileDetails: (String) -> Unit,
): ChatLinkHandlers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentUriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val fileLinkOpener = ai.antigem.ui.files.rememberFileLinkOpener(
        onOpenedInIde = onNavigateToIde,
        onPreviewMarkdown = { mdPath ->
            scope.launch {
                val content = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val f = File(mdPath)
                    if (f.isFile && f.canRead()) runCatching { f.readText() }.getOrNull()
                    else IdeApiClient.readFile(mdPath)
                }
                if (content != null) onPreviewMarkdown(mdPath to content)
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
    val activeIdeProject by IdeDaemonManager.activeProject.collectAsState()
    val cloudProjectsForLinks by ai.antigem.data.agent.agy.AgyCloud.projects.collectAsState()
    val linkRuntimeId = currentConv?.let { conversation ->
        if (conversation.paseo) viewModel.paseoBackend.fileRuntimeId(conversation.id)
        else viewModel.workspaceRuntimeId(conversation)
    }
    val localFileLinks = currentConv?.let { !it.isCloud && (!it.paseo || linkRuntimeId != null) } == true &&
        !AuthPreferences.isRemoteEndpoint()
    // 当模型只输出文件名或相对子路径（如 ChatStyle.kt、ui/chat/ChatScreen.kt）时，
    // 先检查直接拼接路径；若不存在则在当前工作区中按路径后缀/文件名自动定位真实文件。
    suspend fun resolveRelativeFallback(rawPath: String, directPath: String, searchRoot: String?): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.startsWith("~")) return directPath
        if (ai.antigem.data.files.FileProbe.probe(directPath) !is ai.antigem.data.files.FileProbe.Result.Unavailable) {
            return directPath
        }
        val rootDir = searchRoot?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return directPath
        val wantDir = trimmed.endsWith("/")
        val normalized = trimmed.removePrefix("./").trimEnd('/')
        if (normalized.isEmpty()) return directPath
        val rootName = rootDir.substringAfterLast('/')
        if (rootName.isNotEmpty() && normalized.startsWith("$rootName/", ignoreCase = true)) {
            val stripped = "$rootDir/${normalized.substring(rootName.length + 1)}"
            if (ai.antigem.data.files.FileProbe.probe(stripped) !is ai.antigem.data.files.FileProbe.Result.Unavailable) {
                return stripped
            }
        }
        val candidates = ai.antigem.data.files.FileExplorerApi.searchFileNames(
            dir = rootDir,
            query = normalized,
            limit = 50,
            filesOnly = !wantDir
        )
        val suffix = "/$normalized"
        val best = candidates
            .filter { if (wantDir) it.isDir else !it.isDir }
            .mapNotNull { entry ->
                val clean = entry.path.trimEnd('/')
                val score = when {
                    clean.endsWith(suffix, ignoreCase = false) -> 0
                    clean.endsWith(suffix, ignoreCase = true) -> 1
                    !normalized.contains('/') && entry.name.equals(normalized, ignoreCase = false) -> 2
                    !normalized.contains('/') && entry.name.equals(normalized, ignoreCase = true) -> 3
                    else -> return@mapNotNull null
                }
                Triple(score, clean.length, entry.path)
            }
            .minWithOrNull(compareBy<Triple<Int, Int, String>>({ it.first }, { it.second }))
        return best?.third ?: directPath
    }

    fun localDirExists(rawDir: String?, runtime: ai.antigem.data.local.RuntimeEnvironment?): Boolean {
        val clean = rawDir?.removePrefix("file://")?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val hostMapped = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, clean)
        if (File(hostMapped).isDirectory) return true
        if (runtime != null) {
            val guestHost = ai.antigem.data.local.RuntimeEnvironments.guestHostFile(context, runtime, clean)
            if (guestHost?.isDirectory == true) return true
        }
        return false
    }

    fun rebaseStaleProjectPath(rawAbsPath: String, activeProjectPath: String?): String? {
        val activeClean = activeProjectPath?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
        val hostDirect = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, rawAbsPath)
        if (File(hostDirect).exists()) return null
        val hostRoot = ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(context).absolutePath.trimEnd('/') + "/"
        if (!hostDirect.startsWith(hostRoot)) return null
        val relAfterRoot = hostDirect.removePrefix(hostRoot)
        val slash = relAfterRoot.indexOf('/')
        if (slash <= 0 || slash >= relAfterRoot.length - 1) return null
        val relInsideProject = relAfterRoot.substring(slash + 1)
        val rebased = "$activeClean/$relInsideProject"
        val rebasedHost = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, rebased)
        return if (File(rebasedHost).exists()) rebased else null
    }

    // All file-reference actions use the same session directory and runtime binding.
    suspend fun resolveFileReference(reference: ChatSourceReference, directoryHint: String? = null): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!localFileLinks) {
                val direct = resolveChatFileLink(reference.path, linkWorkspace)
                val root = linkWorkspace?.removePrefix("file://")?.takeIf { it.isNotBlank() }
                return@withContext resolveRelativeFallback(reference.path, direct, root)
            }
            val runtimeId = linkRuntimeId
                ?: ai.antigem.data.local.RuntimeEnvironments.current(context).takeIf { it.isInstalled }?.id
            val runtime = runtimeId?.let { ai.antigem.data.local.RuntimeEnvironments.byId(context, it) }
            val home = runtime?.homePath
            val activeProjectPath = activeIdeProject?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }
            val sessionWorkspace = linkWorkspace?.takeIf { it.isNotBlank() }
            val baseDir = when {
                sessionWorkspace != null && localDirExists(sessionWorkspace, runtime) -> sessionWorkspace
                activeProjectPath != null && localDirExists(activeProjectPath, runtime) -> activeProjectPath
                sessionWorkspace != null -> sessionWorkspace
                !home.isNullOrBlank() -> home
                else -> ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(context).absolutePath
            }
            if (home == null && (reference.path == "~" || reference.path.startsWith("~/"))) {
                throw java.io.IOException("无法确认主目录所属的运行环境。")
            }
            // An unbound chat may list the children of a project explicitly named in this paragraph.
            if (directoryHint != null && (baseDir.isBlank() || baseDir.removePrefix("file://").trimEnd('/') == home) &&
                reference.path.isNotBlank() && '/' !in reference.path && reference.path !in setOf(".", "..", "~")
            ) {
                val hinted = resolveChatFileLink(reference.path, directoryHint, home)
                val host = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, hinted)
                if (host != hinted && File(host).exists()) {
                    return@withContext ai.antigem.data.local.RustPublicServices.chatFilePath(context, hinted, runtimeId)
                }
            }
            val rebasedAbs = if (reference.path.startsWith("/")) rebaseStaleProjectPath(reference.path, activeProjectPath) else null
            val resolved = rebasedAbs ?: resolveChatFileLink(reference.path, baseDir, home)
            val mapped = ai.antigem.data.local.RustPublicServices.chatFilePath(context, resolved, runtimeId)
            val searchRoot = runCatching {
                ai.antigem.data.local.RustPublicServices.chatFilePath(context, baseDir.removePrefix("file://"), runtimeId)
            }.getOrNull()
            val primary = resolveRelativeFallback(reference.path, mapped, searchRoot)
            if (primary != mapped || activeProjectPath == null) return@withContext primary
            val activeRoot = runCatching {
                ai.antigem.data.local.RustPublicServices.chatFilePath(context, activeProjectPath, runtimeId)
            }.getOrNull()
            if (activeRoot != null && activeRoot != searchRoot &&
                ai.antigem.data.files.FileProbe.probe(primary) is ai.antigem.data.files.FileProbe.Result.Unavailable
            ) {
                val altDirect = runCatching {
                    ai.antigem.data.local.RustPublicServices.chatFilePath(
                        context,
                        resolveChatFileLink(reference.path, activeProjectPath, home),
                        runtimeId
                    )
                }.getOrNull() ?: primary
                resolveRelativeFallback(reference.path, altDirect, activeRoot)
            } else primary
        }

    fun withChatFile(rawUrl: String, directoryHint: String? = null, action: (String, ChatSourceReference) -> Unit) {
        scope.launch {
            try {
                val reference = parseChatSourceReference(rawUrl)
                val path = resolveFileReference(reference, directoryHint)
                if (path.isNotBlank()) action(path, reference)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatScreen", "Unable to resolve chat file link", e)
                val fallback = context.getString(R.string.workspace_file_cannot_read, rawUrl)
                AppToastHelper.showToast(ai.antigem.data.files.FileExplorerApi.localizeError(e.message, fallback), ChatToastType.ERROR)
            }
        }
    }
    val cloudCommitBaseUrl = remember(currentConv?.isCloud, currentConv?.cloudProjectId, cloudProjectsForLinks) {
        if (currentConv?.isCloud != true) return@remember null
        val targetId = currentConv.cloudProjectId?.takeIf { it.isNotBlank() }
            ?: ai.antigem.data.agent.agy.AgyCloud.selectedProjectId.value
        val project = cloudProjectsForLinks.firstOrNull { it.id == targetId } ?: cloudProjectsForLinks.firstOrNull()
        val repo = project?.repos?.firstOrNull {
            it.type.startsWith("github", ignoreCase = true) || it.url.contains("github.com", ignoreCase = true)
        } ?: project?.repos?.firstOrNull()
        val rawUrl = repo?.url?.trim().orEmpty()
        when {
            rawUrl.startsWith("https://", ignoreCase = true) || rawUrl.startsWith("http://", ignoreCase = true) ->
                rawUrl.removeSuffix(".git").trimEnd('/')
            repo?.resource_id?.contains('/') == true && !repo.resource_id.contains(' ') ->
                "https://github.com/${repo.resource_id.trim().removePrefix("/").removeSuffix(".git")}"
            repo?.display_name?.contains('/') == true && !repo.display_name.contains(' ') ->
                "https://github.com/${repo.display_name.trim().removePrefix("/").removeSuffix(".git")}"
            else -> null
        }
    }
    val commitWorkspace = remember(currentConv?.isCloud, currentConv?.workspaceUri, linkWorkspace, activeIdeProject?.path, localFileLinks) {
        if (currentConv?.isCloud == true) return@remember null
        val candidate = currentConv?.let { it.workingDirectory?.takeIf { d -> d.isNotBlank() } ?: it.workspaceUri }
            ?.ifBlank { linkWorkspace.orEmpty() }
            ?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        val activePath = activeIdeProject?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        if (!localFileLinks) return@remember candidate ?: activePath
        val candidateExists = candidate != null && File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, candidate)).isDirectory
        val activeExists = activePath != null && File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, activePath)).isDirectory
        when {
            candidateExists -> candidate
            activeExists -> activePath
            else -> candidate ?: activePath
        }
    }
    val gitLinkScope = ai.antigem.data.local.RustPublicServices.gitConnectionScope()
    val fileLinkHandler = remember(scope, conversations, currentConv?.id, currentConv?.isCloud, linkWorkspace, linkRuntimeId, localFileLinks, activeIdeProject?.path, commitWorkspace, cloudCommitBaseUrl, gitLinkScope, listState, feedSize, isAtBottom) {
        FileLinkHandler(
            previewWorkspace = if (localFileLinks) linkWorkspace else null,
            resolveMediaPath = if (localFileLinks) { raw -> resolveFileReference(parseChatSourceReference(raw)) } else null,
            onOpenCommit = when {
                currentConv?.isCloud == true -> cloudCommitBaseUrl?.let { repoBase ->
                    { hash: String ->
                        runCatching { currentUriHandler.openUri("$repoBase/commit/$hash") }
                            .onFailure { AppToastHelper.showToast("无法打开云端提交链接", ChatToastType.ERROR) }
                    }
                }
                commitWorkspace != null -> { hash: String ->
                    if (gitLinkScope == ai.antigem.data.local.RustPublicServices.gitConnectionScope()) {
                        IdeDaemonManager.requestCommitReference(commitWorkspace, hash)
                        onNavigateToIde()
                    } else AppToastHelper.showToast("Git 连接或运行环境已变化，请重新打开引用。", ChatToastType.ERROR)
                }
                else -> null
            },
            onOpenFile = { rawUrl ->
                try {
                    if (rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true) || rawUrl.startsWith("content://", true)) {
                        currentUriHandler.openUri(rawUrl)
                    } else {
                        withChatFile(rawUrl) { path, reference -> fileLinkOpener.open(path, reference.line, reference.column) }
                    }
                } catch (e: Exception) {
                    Log.e("ChatScreen", "Error opening file link $rawUrl", e)
                }
            },
            onOpenFileInDirectory = { rawUrl, directory ->
                withChatFile(rawUrl, directory) { path, ref -> fileLinkOpener.open(path, ref.line, ref.column) }
            },
            onOpenWith = { rawUrl -> withChatFile(rawUrl) { path, _ -> fileLinkOpener.openWith(path) } },
            onShowDetails = { rawUrl -> withChatFile(rawUrl) { path, _ -> onShowFileDetails(path) } },
            onOpenAgentDiff = { eventId, entry ->
                if (entry.diffPreview.isNotBlank()) {
                    scope.launch {
                        val resolvedPath = runCatching {
                            resolveFileReference(parseChatSourceReference(entry.path))
                        }.getOrNull()?.takeIf { it.isNotBlank() } ?: entry.path
                        IdeDaemonManager.openDiffTab(resolvedPath, entry.diffPreview, isStaged = false,
                            agentEventId = "${currentConv?.id.orEmpty()}:$eventId")
                        onNavigateToIde()
                    }
                }
            },
            onOpenConversation = { convId ->
                val cleanId = convId.trim()
                val target = conversations.find { it.id.equals(cleanId, ignoreCase = true) }
                if (target != null) {
                    val currentId = currentConv?.id
                    if (!currentId.isNullOrBlank() && !currentId.equals(target.id, ignoreCase = true)) {
                        saveCurrentScroll()
                        conversationBackStack.add(currentId)
                    }
                    viewModel.selectConversation(target.id)
                    if (drawerState.isOpen) scope.launch { drawerState.close() }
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
    return ChatLinkHandlers(fileLinkOpener, fileLinkHandler, safeUriHandler)
}

@Composable
private fun ChatScreenGlobalEffects(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    isVisible: Boolean,
    conversations: List<ai.antigem.domain.model.Conversation>,
    systemCanSend: Boolean,
    cloudEnabled: Boolean,
    onOpenOpenCodeProviders: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isAnyGenerationOrTaskActive by viewModel.isAnyGenerationOrTaskActive.collectAsStateWithLifecycle()

    LaunchedEffect(isVisible) {
        if (!isVisible) drawerState.snapTo(DrawerValue.Closed)
    }
    val drawerScreenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val drawerValueBeforeResize = remember(drawerScreenWidthDp) { drawerState.targetValue }
    LaunchedEffect(drawerScreenWidthDp) {
        withFrameNanos { }
        withFrameNanos { }
        if (drawerState.currentValue != drawerValueBeforeResize && !drawerState.isAnimationRunning) {
            drawerState.snapTo(drawerValueBeforeResize)
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onAppForegrounded()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(isAnyGenerationOrTaskActive) {
        val window = (context as? Activity)?.window
        if (isAnyGenerationOrTaskActive) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val drawerKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) {
            focusManager.clearFocus(force = true)
            drawerKeyboard?.hide()
        }
    }
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) viewModel.onDrawerOpened()
    }
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        viewModel.openCodeBackend.toasts.collect {
            if (ai.antigem.domain.model.AgentKind.OPENCODE in viewModel.enabledAgents.value) {
                AppToastHelper.showToast(it, ChatToastType.INFO)
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.codexBackend.toasts.collect {
            if (ai.antigem.domain.model.AgentKind.CODEX in viewModel.enabledAgents.value) {
                AppToastHelper.showToast(it, ChatToastType.INFO)
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.claudeAccount.messages.collect {
            if (ai.antigem.domain.model.AgentKind.CLAUDE in viewModel.enabledAgents.value) {
                AppToastHelper.showToast(it, ChatToastType.INFO)
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.dshBackend.toasts.collect {
            if (ai.antigem.domain.model.AgentKind.DSH in viewModel.enabledAgents.value) {
                AppToastHelper.showToast(it, ChatToastType.INFO)
            }
        }
    }
    LaunchedEffect(Unit) {
        ai.antigem.ui.opencode.OpenCodeUiEvents.openProviders.collect { onOpenOpenCodeProviders() }
    }
    LaunchedEffect(enabledAgents) {
        if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents) {
            ai.antigem.data.agent.agy.AgyCloud.init(context)
        }
    }
    LaunchedEffect(systemCanSend, cloudEnabled, enabledAgents) {
        if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents && systemCanSend && cloudEnabled) {
            ai.antigem.data.agent.agy.AgyCloud.refreshProjects()
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.authFeedbackMessage.collect { msg ->
                if (ai.antigem.domain.model.AgentKind.AGY in viewModel.enabledAgents.value) {
                    AppToastHelper.showToast(msg)
                }
            }
        }
    }
    LaunchedEffect(Unit) { IdeDaemonManager.loadProjects(conversations) }
    LaunchedEffect(Unit) {
        IdeDaemonManager.serverReconnectedEvent.collect { IdeDaemonManager.loadProjects(conversations) }
    }
}

@Composable
private fun ChatSettingsOverlay(
    request: ChatSettingsRequest?,
    isVisible: Boolean,
    viewModel: ChatViewModel,
    statuses: ChatAgentStatuses,
    onInstallLocalTools: () -> Unit,
    onNavigateToTerminal: () -> Unit,
    onDismiss: () -> Unit,
) {
    val claudeSettingsDeps = remember(viewModel) {
        ai.antigem.ui.claude.ClaudeSettingsDeps(
            viewModel.claudeAccount, viewModel.claudeConfig, viewModel.claudeBackend, viewModel.claudePrefs
        )
    }
    var skipSettingsExit by remember { mutableStateOf(false) }
    var lastRequest by remember { mutableStateOf<ChatSettingsRequest?>(null) }
    val visible = request != null
    if (request != null) lastRequest = request
    LaunchedEffect(visible) {
        if (visible) skipSettingsExit = false
    }
    AnimatedVisibility(
        visible = visible,
        enter = AppMotion.Transitions.sidePanelEnter(LocalReducedMotion.current),
        exit = if (skipSettingsExit) androidx.compose.animation.ExitTransition.None
            else AppMotion.Transitions.sidePanelExit(LocalReducedMotion.current),
        modifier = Modifier.fillMaxSize()
    ) {
        val active = request ?: lastRequest ?: ChatSettingsRequest()
        SettingsDialog(
            isActive = isVisible && visible,
            authPreferences = viewModel.authPreferences,
            agyBackend = viewModel.agyBackend,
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
            agySettingsUseAcp = active.agyUseAcp.takeIf {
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
            onInstallLocalTools = onInstallLocalTools,
            onOpenLocalTerminal = onNavigateToTerminal,
            onOpenProject = { project ->
                viewModel.selectChatWorkspace(project)
            },
            onDismiss = onDismiss,
            onPredictiveDismiss = {
                skipSettingsExit = true
                onDismiss()
            }
        )
    }
}

@Composable
private fun ChatAccountsDialogHost(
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
            runtimeGate?.copy(agent = it.agent) ?: it
        }
    val openRuntimeSetup = {
        scope.launch { drawerState.close() }
        onOpenSettings(ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.SERVERS))
    }
    ai.antigem.ui.agents.AccountsDialog(
        agy = gated(overviewAgy),
        agyIdentity = if (runtimeGate != null) null else if (statuses.selectedAgyAcpMode) acpAccount?.email else if (statuses.agyAuthInfo.isLoggedIn)
            listOf(statuses.agyAuthInfo.email, statuses.agyAuthInfo.userTier.ifBlank { statuses.agyAuthInfo.planName })
                .filter { it.isNotBlank() }.joinToString(" · ") else null,
        onAgySettings = if (runtimeGate != null) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(section = ai.antigem.ui.settings.SettingsSection.AGY_CLI))
            }
        },
        claude = gated(statuses.claudeEntry),
        claudeIdentity = if (runtimeGate != null) null else statuses.claudeStatus?.auth?.takeIf { it.loggedIn }?.email,
        onClaudeSettings = if (runtimeGate != null) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.CLAUDE_PAGE,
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
                    codexPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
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
                    openCodePage = if (overviewOpenCode.isReady) ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                        else ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER
                ))
            }
        },
        dsh = gated(statuses.dshEntry),
        dshIdentity = if (runtimeGate != null) null else statuses.dshAccountState.profile?.let { profile ->
            listOfNotNull(profile.name, profile.contact).distinct().joinToString(" · ").ifBlank { null }
        },
        onDshSettings = if (runtimeGate != null) openRuntimeSetup else {
            {
                scope.launch { drawerState.close() }
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.DSH_PAGE,
                    dshPage = ai.antigem.ui.dsh.DshSettingsPage.ACCOUNT
                ))
            }
        },
        onDismiss = onDismiss
    )
}

@Composable
private fun ChatCheckpointAndActionDialogsHost(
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
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .clickable {
                                onSetRestoreSheetFor(action.message to cp)
                                onClearPendingMessageAction()
                            }
                            .padding(horizontal = 6.dp, vertical = 6.dp)
                    ) {
                        Icon(DsRoundedIcons.History, null, tint = AppColors.info, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.chat_screen_put_files_back_too_use_this_message), fontSize = 13.5.sp, color = AppColors.info)
                    }
                }
            } else null
        )
    }
}

@Composable
private fun ChatNativeOverlaysHost(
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
            CodexGoalSheet(viewModel.codexBackend, conversationId, onDismissCodexGoal)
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
