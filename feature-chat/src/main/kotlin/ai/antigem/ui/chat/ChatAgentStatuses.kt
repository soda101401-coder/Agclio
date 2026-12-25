package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedTools
import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.ui.agents.AgentStatusAction
import ai.antigem.ui.agents.AgentStatusEntry
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Single-source route payload for opening SettingsDialog from ChatScreen. */
internal data class ChatSettingsRequest(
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
    val returnToChat: Boolean = false,
)

@Composable
internal fun agyAcpStatusEntry(
    account: ai.antigem.data.agent.acp.AgyAcpAccount?,
    overview: Boolean,
    signingIn: Boolean = false,
    onSignIn: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
): ai.antigem.ui.agents.AgentStatusEntry {
    val ready = account?.verifiedSession == true || account?.state == "authenticated"
    val signedOut = account?.state == "unauthenticated"
    val action = when {
        signingIn -> null
        signedOut && onSignIn != null -> ai.antigem.ui.agents.AgentStatusAction(stringResource(R.string.agclio_chat_connection_sign_in_again), onSignIn)
        onOpenSettings != null -> ai.antigem.ui.agents.AgentStatusAction(stringResource(R.string.agclio_chat_connection_agy_account), onOpenSettings)
        else -> null
    }
    return ai.antigem.ui.agents.AgentStatusEntry(
        agent = AgentKind.AGY,
        label = if (overview) {
            when {
                signingIn -> stringResource(R.string.agclio_chat_connection_agy_acp_signing_in)
                ready -> stringResource(R.string.agclio_chat_connection_agy_acp_signed_in)
                signedOut -> stringResource(R.string.agclio_chat_connection_agy_acp_signed_out)
                else -> stringResource(R.string.agclio_chat_connection_agy_acp_unverified)
            }
        } else {
            when {
                signingIn -> stringResource(R.string.agclio_chat_connection_browser_auth)
                ready -> stringResource(R.string.agclio_chat_connection_agy_acp_ready)
                signedOut -> stringResource(R.string.agclio_chat_connection_login_required)
                else -> stringResource(R.string.agclio_chat_connection_agy_acp_verify)
            }
        },
        color = when {
            ready -> AppColors.success
            signedOut -> AppColors.warning
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        detail = if (overview) null else account?.email ?: stringResource(R.string.agclio_chat_connection_agy_acp_detail),
        action = action,
        pending = signingIn,
        isReady = ready,
        isSignedOut = signedOut,
    )
}

@Stable
internal data class ChatAgentStatuses(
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
    val observedAgyAcpAccount: ai.antigem.data.agent.acp.AgyAcpAccount?,
    val agyAcpAccount: ai.antigem.data.agent.acp.AgyAcpAccount?,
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
    val codexPending: List<ai.antigem.data.session.ApprovalItem>,
    val openClaudeChatLogin: () -> Unit,
    val openClaudeSettings: (ai.antigem.ui.claude.ClaudeSettingsPage) -> Unit,
    val localRuntimeEntry: ai.antigem.ui.agents.AgentStatusEntry? = null,
    val dshRemote: Boolean = false,
    val ownerSetup: AgentStatusEntry? = null,
    val agentChoiceEntry: AgentStatusEntry? = null,
    val focusedRustAuth: ProviderAuthStatus? = null,
) {
    val openClaudeSetup: () -> Unit = { openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) }

    fun engineStatus(mode: ChatAgentMode): ai.antigem.ui.agents.AgentStatusEntry? {
        if (ownerSetup != null) return ownerSetup
        if (localRuntimeEntry != null && !(mode.isDsh && dshRemote)) return localRuntimeEntry
        if (agentChoiceEntry != null) return agentChoiceEntry
        if (isAgyAcpChat && agyEntry?.requiresSetup == true) return agyEntry
        val raw = when {
            mode.isAgy -> agyEntry
            mode.isClaude -> claudeSessionEntry?.takeUnless { claudeChatState != claudeOwnerState && !serverRestarting }
            mode.isOpenCode -> openCodeEntry
            mode.isCodex -> codexSessionEntry
            mode.isDsh -> dshEntry
            else -> null
        } ?: return null
        val isRemote = AuthPreferences.isRemoteEndpoint() || (mode.isDsh && dshRemote)
        // In local Rust-hosted mode, CLIs wake transparently on send; never block the chat
        // screen with manual "offline / start server / restart" prompts. Only surface
        // actionable setup or login prompts (needsInstall, isSignedOut, or active sign-in).
        return if (isRemote || raw.requiresSetup || (raw.pending && raw.action != null)) raw else null
    }
}

@Composable
internal fun rememberChatAgentStatuses(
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
    val openCodePending = if (mode.isOpenCode) viewModel.openCodePendingPermissions.collectAsStateWithLifecycle().value else emptyList()
    val openCodeState by viewModel.openCodeState.collectAsStateWithLifecycle()
    val openCodeStatus by viewModel.openCodeStatus.collectAsStateWithLifecycle()
    val openCodeModelsError = if (mode.isOpenCode) viewModel.openCodeChatModelsError.collectAsStateWithLifecycle().value else null
    val codexPending = if (mode.isCodex) {
        viewModel.codexRequestBackend(currentConv)?.pendingApprovals?.collectAsStateWithLifecycle()?.value.orEmpty()
    } else emptyList()
    val codexState by viewModel.codexState.collectAsStateWithLifecycle()
    val codexStatus by viewModel.codexStatus.collectAsStateWithLifecycle()
    val codexAccount by viewModel.codexAccount.collectAsStateWithLifecycle()
    val codexModelsError = if (mode.isCodex) viewModel.codexModelsError.collectAsStateWithLifecycle().value else null
    val focusedCodexAccount = if (mode.isCodex) viewModel.codexFocusedNativeAccount.collectAsStateWithLifecycle().value else null
    val runtimeSelection by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val localEndpoint = !AuthPreferences.isRemoteEndpoint()
    val activeProfile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }
        .collectAsStateWithLifecycle(initialValue = null)
    val rustAuthCatalog by RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val rustAuthStatuses = RustBridgeControlStore.currentAuthRows(rustAuthCatalog)
    fun authFor(provider: ProviderId, ownsRoute: Boolean = true) =
        localChatAuthStatus(rustAuthStatuses[provider], activeProfile, localEndpoint && ownsRoute && currentConv?.isCloud != true)
    val statusActionScope = rememberCoroutineScope()
    val localRestartHost: (() -> Unit)? = if (localEndpoint) {
        {
            statusActionScope.launch {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ai.antigem.data.local.LocalServerManager.prepareLocalChatHost(context)
                        RustBridgeControlStore.refreshAll(force = true)
                    }
                    viewModel.retryConnections()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AppToastHelper.showToast(
                        failure.message ?: context.getString(R.string.main_ui_the_local_server_is_not_running),
                        ChatToastType.ERROR,
                    )
                }
            }
        }
    } else null
    val codexOwner = currentConv?.id?.takeIf { mode.isCodex }?.let(viewModel::codexNativeRuntimeId)
    val codexInSelectedRuntime = codexOwner == runtimeSelection.id
    val focusedCodexSnapshot = focusedCodexAccount?.takeIf { it.first == currentConv?.id }?.second
    val scopedCodexState = if (codexInSelectedRuntime) codexState else focusedCodexSnapshot?.state
    val scopedCodexAccount = if (codexInSelectedRuntime) codexAccount else focusedCodexSnapshot?.account

    val dshRemoteUrl by viewModel.dshRemoteBaseUrl.collectAsStateWithLifecycle()
    val dshRemote = dshRemoteUrl.isNotBlank()
    val observedDshRuntime by viewModel.dshRuntimeStatus.collectAsStateWithLifecycle()
    val dshRuntimeStatus = observedDshRuntime.takeIf { !dshRemote && it.runtimeId == runtimeSelection.id }
        ?: ai.antigem.data.local.DshLocalRuntime.Status()
    val observedDshAccount by viewModel.dshChatAccountState.collectAsStateWithLifecycle()
    val dshRustAuth = authFor(ProviderId.DSH, !dshRemote)
    val dshAccountState = when (dshRustAuth.authBlock()) {
        ChatAuthBlock.SIGNING_IN -> observedDshAccount.copy(phase = ai.antigem.data.agent.dsh.DshAccountManager.Phase.SIGNING_IN, profile = null)
        ChatAuthBlock.SIGN_IN -> observedDshAccount.copy(phase = ai.antigem.data.agent.dsh.DshAccountManager.Phase.SIGNED_OUT, profile = null)
        null -> if (dshRustAuth?.phase == AuthPhase.SIGNED_IN && !observedDshAccount.signingIn) {
            observedDshAccount.copy(phase = ai.antigem.data.agent.dsh.DshAccountManager.Phase.SIGNED_IN)
        } else observedDshAccount
    }
    val observedDshConnected by viewModel.dshChatConnected.collectAsStateWithLifecycle()
    val dshConnected = observedDshConnected && (dshRemote || observedDshRuntime.runtimeId == runtimeSelection.id)
    val dshError by viewModel.dshConversationError.collectAsStateWithLifecycle()
    val dshPending = if (mode.isDsh) {
        val pending = viewModel.dshPendingInteractions.collectAsStateWithLifecycle().value
        currentConv?.id?.let(pending.sessions::get)
    } else null
    val dshPendingApprovals = dshPending?.approvals.orEmpty()
    val dshPendingQuestions = dshPending?.questions.orEmpty()

    LaunchedEffect(currentConv?.id, mode.isCodex, mode.isOpenCode, mode.isDsh, runtimeSelection.id, runtimeSelection.isInstalled, dshRemote) {
        if (mode.isCodex) viewModel.refreshAgentModelsForChat(AgentKind.CODEX)
        if (mode.isOpenCode) viewModel.refreshAgentModelsForChat(AgentKind.OPENCODE)
        if (mode.isDsh) viewModel.refreshAgentModelsForChat(AgentKind.DSH, dshRuntimeReady = dshRemote || runtimeSelection.isInstalled)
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
                        if (viewModel.codexNativeRuntimeId(id)?.let { it != runtimeSelection.id } == true)
                            viewModel.refreshCodexFocusedNativeAccount(id)
                        delay(30_000)
                    }
                }
            }
            if (mode.isOpenCode) launch {
                ai.antigem.data.local.RustOpenCodeRuntime.bindingRevision.collectLatest {
                    while (true) {
                        scopedOpenCodeState = if (viewModel.openCodeNativeRuntimeId(id) == runtimeSelection.id)
                            null else viewModel.openCodeNativeSessionState(id)
                        delay(30_000)
                    }
                }
            }
        }
    }
    val openCodeChatState = if (mode.isOpenCode) scopedOpenCodeState ?: openCodeState else openCodeState

    val claudePending = if (mode.isClaude) viewModel.claudePendingPermissions.collectAsStateWithLifecycle().value else emptyList()
    val claudeStatus by viewModel.claudeAccountStatus.collectAsStateWithLifecycle()
    val claudeModelsError = if (mode.isClaude) viewModel.claudeModelsError.collectAsStateWithLifecycle().value else null
    val claudeState by viewModel.claudeAccountState.collectAsStateWithLifecycle()
    val claudeNativeAccount = if (mode.isClaude) viewModel.claudeSessionAccount.collectAsStateWithLifecycle().value else null
    val claudeStatusError by viewModel.claudeStatusError.collectAsStateWithLifecycle()
    val claudeSessionOwner = currentConv?.id?.takeIf { mode.isClaude }?.let(viewModel::claudeNativeRuntimeId)
    val claudeBound = mode.isClaude && currentConv?.id?.let(viewModel::claudeRequiresNativeAccount) == true
    val claudeSessionAccount = claudeNativeAccount?.takeIf { it.sessionId == currentConv?.id && it.runtimeId == claudeSessionOwner }
    val claudeForeignRuntime = claudeBound && claudeSessionOwner != null && claudeSessionOwner != runtimeSelection.id
    val claudeRustAuth = authFor(ProviderId.CLAUDE)
    val usesClaudeByok = mode.isClaude && ai.antigem.data.agent.claude.ClaudeSessionFacade.providerOf(selectedModelId).isNotEmpty()
    fun displayClaudeState(state: ai.antigem.data.agent.claude.ClaudeStatus, auth: ProviderAuthStatus?) =
        when {
            state == ai.antigem.data.agent.claude.ClaudeStatus.NOT_INSTALLED ||
                state == ai.antigem.data.agent.claude.ClaudeStatus.BRIDGE_OUTDATED -> state
            usesClaudeByok -> if (state == ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT ||
                state == ai.antigem.data.agent.claude.ClaudeStatus.SIGNING_IN) ai.antigem.data.agent.claude.ClaudeStatus.READY else state
            auth.authBlock() == ChatAuthBlock.SIGNING_IN -> ai.antigem.data.agent.claude.ClaudeStatus.SIGNING_IN
            auth.authBlock() == ChatAuthBlock.SIGN_IN -> ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT
            else -> state
        }
    val claudeOwnerState = when {
        !claudeBound -> claudeState
        claudeSessionOwner == null -> ai.antigem.data.agent.claude.ClaudeStatus.ERROR
        claudeSessionAccount != null -> claudeSessionAccount.state
        claudeForeignRuntime -> ai.antigem.data.agent.claude.ClaudeStatus.BRIDGE_OFFLINE
        else -> claudeState
    }
    val claudeChatAuth = claudeRustAuth.takeUnless { usesClaudeByok || claudeBound && claudeSessionOwner != runtimeSelection.id }
    val claudeChatState = displayClaudeState(claudeOwnerState, claudeChatAuth)
    val openClaudeChatLogin = {
        if (claudeForeignRuntime) AppToastHelper.showToast(
            context.getString(R.string.agclio_chat_connection_claude_login_in_runtime, claudeSessionOwner ?: context.getString(R.string.agclio_chat_connection_unknown_runtime)),
            ChatToastType.INFO
        ) else onShowClaudeLogin()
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
    val selectedAgyAcpMode = !AuthPreferences.isRemoteEndpoint() &&
        ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp"
    val agyAcpMode = !AuthPreferences.isRemoteEndpoint() &&
        (currentConv?.acpProvider == "agy" || selectedAgyAcpMode)
    val observedAgyAcpAccount by viewModel.observedAgyAcpAccount.collectAsStateWithLifecycle()
    val agyAcpLoginUrl by viewModel.observedAgyAcpLoginUrl.collectAsStateWithLifecycle()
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
                    viewModel.signInAgyAcp(currentConv?.id)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AppToastHelper.showToast(failure.message ?: context.getString(R.string.agclio_chat_connection_agy_login_failed), ChatToastType.ERROR)
                } finally {
                    agyAcpSigningIn = false
                }
            }
        }
    }
    val isAgyAcpChat = currentConv?.acpProvider == "agy"
    val agyAcpAccount = if (isAgyAcpChat) null
        else observedAgyAcpAccount?.takeIf { it.runtimeId == runtimeSelection.id }
    LaunchedEffect(currentConv?.id, agyAcpAccount?.email) {
        onResetNativeChildren()
    }
    val showAgyStatus = mode.isAgy || AgentKind.AGY in enabledAgents
    val agyRustAuth = authFor(ProviderId.AGY)
    val codexRustAuth = authFor(ProviderId.CODEX)
    val openCodeOwner = currentConv?.id?.takeIf { mode.isOpenCode }?.let(viewModel::openCodeNativeRuntimeId)
    val openCodeRustAuth = authFor(ProviderId.OPENCODE, openCodeOwner == null || openCodeOwner == runtimeSelection.id)
    val agyIsAcpRoute = isAgyAcpChat || (agyAcpMode && !(mode.isAgy && currentConv?.sessionId?.isNotBlank() == true))
    val selectedCodexState = when {
        codexState == ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED ||
            codexState == ai.antigem.data.agent.codex.CodexState.OUTDATED ||
            codexState == ai.antigem.data.agent.codex.CodexState.DISABLED -> codexState
        codexRustAuth.authBlock() == ChatAuthBlock.SIGN_IN -> ai.antigem.data.agent.codex.CodexState.SIGNED_OUT
        codexRustAuth.authBlock() == ChatAuthBlock.SIGNING_IN -> ai.antigem.data.agent.codex.CodexState.CHECKING
        else -> codexState
    }
    val focusedRustAuth = if (currentConv?.acpProvider != null) null else when {
        mode.isAgy && !agyIsAcpRoute -> agyRustAuth
        mode.isClaude -> claudeChatAuth
        mode.isCodex && (codexOwner == null || codexInSelectedRuntime) -> codexRustAuth
        mode.isDsh -> dshRustAuth
        else -> null
    }
    val rustPreflight by RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    val chatAvailableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    fun preflightFor(provider: ProviderId) = rustPreflight?.providers?.firstOrNull {
        it.provider.equals(provider.wire, ignoreCase = true)
    }
    val agyRustPreflight = preflightFor(ProviderId.AGY)
    val claudeRustPreflight = preflightFor(ProviderId.CLAUDE)
    val openCodeRustPreflight = preflightFor(ProviderId.OPENCODE)
    val codexRustPreflight = preflightFor(ProviderId.CODEX)
    val localRustHostRunning = localEndpoint &&
        rustHostStatus is ai.antigem.data.local.LocalServerStatus.Running
    var agyWaking by remember { mutableStateOf(false) }
    val effectiveAgyConnectionState = when {
        systemConnectionState.status != ai.antigem.data.remote.SystemStatus.OFFLINE -> systemConnectionState
        !localRustHostRunning || agyNotInstalled -> systemConnectionState
        agyRustAuth?.phase == AuthPhase.SIGNED_OUT ||
            agyRustPreflight?.authPhase == AuthPhase.SIGNED_OUT ->
            SystemConnectionState.Connected(
                hubStatus = "online",
                isAuth = false,
                hasCsrfToken = true,
            )
        else ->
            SystemConnectionState.Connected(
                hubStatus = "online",
                isAuth = true,
                hasCsrfToken = true,
            )
    }
    val effectiveClaudeState = displayClaudeState(claudeState, claudeRustAuth).let { state ->
        if (!localRustHostRunning || state != ai.antigem.data.agent.claude.ClaudeStatus.BRIDGE_OFFLINE) state
        else when {
            claudeRustPreflight?.binaryInstalled == false -> ai.antigem.data.agent.claude.ClaudeStatus.NOT_INSTALLED
            claudeRustAuth?.phase == AuthPhase.SIGNED_OUT || claudeRustPreflight?.authPhase == AuthPhase.SIGNED_OUT ->
                ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT
            claudeRustPreflight?.binaryInstalled == true ||
                claudeRustAuth?.phase == AuthPhase.SIGNED_IN -> ai.antigem.data.agent.claude.ClaudeStatus.READY
            else -> state
        }
    }
    val effectiveOpenCodeState = if (!localRustHostRunning || openCodeChatState != ai.antigem.data.agent.opencode.OpenCodeState.OFFLINE) {
        openCodeChatState
    } else when {
        openCodeRustPreflight?.binaryInstalled == false -> ai.antigem.data.agent.opencode.OpenCodeState.NOT_INSTALLED
        openCodeRustPreflight?.binaryInstalled == true ->
            ai.antigem.data.agent.opencode.OpenCodeState.INACTIVE
        else -> openCodeChatState
    }
    val effectiveCodexState = if (!localRustHostRunning || selectedCodexState != ai.antigem.data.agent.codex.CodexState.OFFLINE) {
        selectedCodexState
    } else when {
        codexRustPreflight?.binaryInstalled == false -> ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED
        codexRustAuth?.phase == AuthPhase.SIGNED_OUT || codexRustPreflight?.authPhase == AuthPhase.SIGNED_OUT ->
            ai.antigem.data.agent.codex.CodexState.SIGNED_OUT
        codexRustPreflight?.binaryInstalled == true ||
            codexRustAuth?.phase == AuthPhase.SIGNED_IN -> ai.antigem.data.agent.codex.CodexState.INACTIVE
        else -> selectedCodexState
    }
    val agyHubEntry = if (showAgyStatus) {
        ai.antigem.ui.agents.agyStatusEntry(
            state = effectiveAgyConnectionState,
            rustAuthPhase = when (agyRustAuth.authBlock()) {
                ChatAuthBlock.SIGNING_IN -> AuthPhase.SIGNING_IN
                ChatAuthBlock.SIGN_IN -> AuthPhase.SIGNED_OUT
                null -> null
            },
            authInfo = agyAuthInfo,
            isAuthBusy = isAuthBusy,
            inStartupGrace = isInitialGracePeriod || agyWaking,
            serverRestarting = serverRestarting || (localEndpoint && (rustRestarting || agyWaking)),
            onSignIn = { viewModel.loginToAgyHub() },
            onCheckAuth = { viewModel.checkAgyAuthStatus(userInitiated = true) },
            onRetry = { viewModel.retryConnections() },
            onRestartServer = if (localEndpoint) {
                {
                    if (!agyWaking) {
                        agyWaking = true
                        statusActionScope.launch {
                            try {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    ai.antigem.data.local.LocalServerManager.prepareLocalChatHost(context)
                                    ai.antigem.data.local.LocalServerManager.prepareAgyChat(context, runtimeSelection.id)
                                    RustBridgeControlStore.refreshAll(force = true)
                                }
                                viewModel.checkAgyAuthStatus(userInitiated = true)
                                viewModel.retryConnections()
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                AppToastHelper.showToast(
                                    failure.message ?: context.getString(R.string.main_ui_the_local_server_is_not_running),
                                    ChatToastType.ERROR,
                                )
                            } finally {
                                agyWaking = false
                            }
                        }
                    }
                }
            } else null,
            notInstalled = agyNotInstalled,
            onInstall = {
                onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGY_CLI, agyUseAcp = false))
            },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGY_CLI, agyUseAcp = false))
            }
        )
    } else null
    val agyEntry = if (showAgyStatus) {
        if (agyIsAcpRoute) {
            val missing = rememberMissingAgyCli(
                runtimeSelection,
                enabled = isVisible && agyAcpMode && mode.isAgy && !isAgyAcpChat &&
                    agyAcpAccount?.verifiedSession != true && !agyAcpSigningIn,
            )
            if (missing) AgentStatusEntry(
                AgentKind.AGY, stringResource(R.string.upgrade_201_agy_not_installed), AppColors.warning,
                detail = stringResource(R.string.agclio_setup_install_detail, "Antigravity"),
                action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install)) {
                    onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGY_CLI, agyUseAcp = true))
                },
                needsInstall = true,
            ) else agyAcpStatusEntry(
                account = agyAcpAccount,
                overview = false,
                signingIn = agyAcpSigningIn,
                onSignIn = startAgyAcpSignIn,
                onOpenSettings = {
                    onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGY_CLI, agyUseAcp = true))
                },
            )
        } else agyHubEntry
    } else null
    val claudeEntry = if (mode.isClaude || AgentKind.CLAUDE in enabledAgents) {
        ai.antigem.ui.agents.claudeStatusEntry(
            state = effectiveClaudeState,
            status = claudeStatus,
            error = claudeStatusError,
            serverRestarting = serverRestarting || (!AuthPreferences.isRemoteEndpoint() && rustRestarting),
            onSignIn = onShowClaudeLogin,
            onSetup = { openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) },
            onRestartServer = localRestartHost,
            onRetry = { viewModel.refreshClaudeAccountStatus() },
            authStatus = claudeRustAuth,
        )
    } else null
    val claudeSessionEntry = if (claudeBound) ai.antigem.ui.agents.claudeStatusEntry(
        state = claudeChatState, status = claudeSessionAccount?.status,
        error = claudeSessionAccount?.error ?: if (claudeSessionOwner == null) stringResource(R.string.agclio_chat_connection_claude_runtime_unknown) else null,
        serverRestarting = false,
        onSignIn = openClaudeChatLogin,
        onSetup = { openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) },
        onRestartServer = localRestartHost, onRetry = { viewModel.refreshClaudeChatAccount() },
        authStatus = claudeChatAuth,
    ) else claudeEntry
    val openCodeEntry = if (mode.isOpenCode || AgentKind.OPENCODE in enabledAgents) {
        ai.antigem.ui.agents.openCodeStatusEntry(
            state = effectiveOpenCodeState,
            status = openCodeStatus,
            serverRestarting = if (nativeOpenCode) rustRestarting else serverRestarting,
            onSetup = {
                onOpenSettings(ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER))
            },
            onRestartServer = localRestartHost,
            onRetry = { viewModel.retryAgentConnections(AgentKind.OPENCODE) },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER))
            },
            authStatus = openCodeRustAuth,
        )
    } else null
    val codexEntry = if (mode.isCodex || AgentKind.CODEX in enabledAgents) {
        ai.antigem.ui.agents.codexStatusEntry(
            state = effectiveCodexState,
            status = codexStatus,
            account = codexAccount,
            serverRestarting = if (nativeCodex) rustRestarting else serverRestarting,
            onSetup = {
                onOpenSettings(ChatSettingsRequest(codexPage = ai.antigem.ui.codex.CodexSettingsPage.SERVER))
            },
            onSignIn = {
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE,
                    codexPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                ))
            },
            onRestartServer = localRestartHost,
            onRetry = { viewModel.retryAgentConnections(AgentKind.CODEX) },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(
                    section = ai.antigem.ui.settings.SettingsSection.CODEX_PAGE,
                    codexPage = ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT
                ))
            },
            authStatus = codexRustAuth,
        )
    } else null
    val openOwnerSettings = {
        onOpenSettings(ChatSettingsRequest(section = SettingsSection.SERVERS))
    }
    val codexSessionEntry = if (codexOwner != null && !codexInSelectedRuntime) {
        ai.antigem.ui.agents.codexStatusEntry(
            state = scopedCodexState ?: ai.antigem.data.agent.codex.CodexState.OFFLINE,
            status = null,
            account = scopedCodexAccount,
            serverRestarting = false,
            onSetup = openOwnerSettings,
            onSignIn = openOwnerSettings,
            onRestartServer = localRestartHost,
            onRetry = { viewModel.retryAgentConnections(AgentKind.CODEX) },
            onOpenSettings = openOwnerSettings,
        )
    } else codexEntry
    val linuxInstallStates by ai.antigem.data.local.LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val activeLinuxInstall = RuntimeEnvironments.independentDistro(runtimeSelection)
        ?.let { linuxInstallStates[it] }?.takeIf { it.phase.busy }
    val isLocalRuntimeMissing = !AuthPreferences.isRemoteEndpoint() &&
        currentConv?.isCloud != true &&
        !mode.isPaseo &&
        !isAgyAcpChat &&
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
            remote = dshRemote,
            onSetup = openDshServerSettings,
            onRetry = { viewModel.retryAgentConnections(AgentKind.DSH) },
            onOpenSettings = openDshServerSettings,
            authStatus = dshRustAuth,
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
        val navigator = ai.antigem.navigation.LocalAppNavigator.current
        ai.antigem.ui.agents.AgentStatusEntry(
            agent = currentAgent,
            label = if (installing) stringResource(R.string.agclio_chat_connection_runtime_installing) else stringResource(R.string.agclio_chat_connection_runtime_missing),
            color = if (installing) MaterialTheme.colorScheme.onSurfaceVariant else AppColors.warning,
            detail = if (installing) {
                percent?.let { stringResource(R.string.agclio_chat_connection_runtime_initialize_progress, it) } ?: stringResource(R.string.agclio_chat_connection_runtime_initialize)
            } else {
                stringResource(R.string.agclio_chat_connection_runtime_required, agentName)
            },
            action = ai.antigem.ui.agents.AgentStatusAction(
                if (installing) stringResource(R.string.agclio_chat_connection_runtime_progress) else stringResource(R.string.agclio_chat_connection_runtime_install),
                navigator::openRuntimeSetup
            ),
            needsInstall = true,
            pending = installing,
            isReady = false,
            secondaryAction = if (installing) null else ai.antigem.ui.agents.AgentStatusAction(stringResource(R.string.agclio_chat_connection_connect_remote)) {
                onOpenSettings(ChatSettingsRequest(section = SettingsSection.SERVERS))
            }
        )
    } else null
    val agentEntries = listOfNotNull(agyEntry, claudeEntry, openCodeEntry, codexSessionEntry, dshEntry)
        .filter { it.agent in enabledAgents }

    // A historical session can belong to another runtime; never install or sign in on its behalf here.
    val foreignEntry = when {
        mode.isCodex && codexOwner != null && !codexInSelectedRuntime -> codexSessionEntry
        mode.isOpenCode && currentConv?.id?.let(viewModel::openCodeNativeRuntimeId)?.let { it != runtimeSelection.id } == true -> openCodeEntry
        claudeForeignRuntime -> claudeSessionEntry
        else -> null
    }
    val ownerSetup = foreignEntry?.takeIf { it.requiresSetup || isLocalRuntimeMissing }?.copy(
        label = stringResource(R.string.agclio_setup_original_runtime),
        detail = null,
        isReady = false,
        needsInstall = false,
        isSignedOut = false,
        action = AgentStatusAction(stringResource(R.string.agclio_codex_settings_open_settings)) {
            onOpenSettings(ChatSettingsRequest(section = SettingsSection.SERVERS))
        },
        secondaryAction = null,
    )
    val agentChoiceEntry = if (!hasChosenAgents && currentConv?.acpProvider == null && !mode.isPaseo) AgentStatusEntry(
        agent = AgentKind.AGY, label = stringResource(R.string.main_ui_choose_your_agents), color = AppColors.warning,
        detail = stringResource(R.string.agent_management_choose_first),
        action = AgentStatusAction(stringResource(R.string.agent_management_open)) { onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGENTS)) },
        isReady = false
    ) else null
    return ChatAgentStatuses(
        agentChoiceEntry = agentChoiceEntry,
        focusedRustAuth = focusedRustAuth,
        dshRemote = dshRemote,
        ownerSetup = ownerSetup,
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
        codexEffectiveState = if (mode.isCodex && codexOwner != null && !codexInSelectedRuntime) {
            scopedCodexState ?: ai.antigem.data.agent.codex.CodexState.OFFLINE
        } else selectedCodexState,
        codexStatus = codexStatus,
        codexAccount = codexAccount,
        codexModelsFailed = codexModelsError != null,
        codexPending = codexPending,
        openClaudeChatLogin = openClaudeChatLogin,
        openClaudeSettings = openClaudeSettings,
        localRuntimeEntry = localRuntimeEntry,
    )
}

@Composable
private fun rememberMissingAgyCli(runtime: ai.antigem.data.local.RuntimeEnvironment, enabled: Boolean): Boolean {
    if (!enabled || !runtime.isInstalled || !runtime.supportsStdio) return false

    val context = LocalContext.current
    val job by remember(runtime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(runtime.id, "agy") }
        .collectAsStateWithLifecycle(initialValue = null)
    val states by ai.antigem.data.local.LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val executors by ai.antigem.data.local.LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val phase = RuntimeEnvironments.independentDistro(runtime)?.let { states[it]?.phase }
    var missing by remember(runtime.identity, phase, executors, job?.running, job?.inventoryRevision) {
        mutableStateOf(false)
    }
    LaunchedEffect(runtime.identity, phase, executors, job?.running, job?.inventoryRevision) {
        if (job?.running != true) {
            missing = SharedTools.inspectSelectedCli(context, runtime, "agy")?.installed == false
        }
    }
    return missing
}
