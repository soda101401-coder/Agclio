package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedTools
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.data.remote.SystemStatus
import ai.antigem.data.remote.localAgyHubConnection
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
    val agyHubConnection: SystemConnectionState,
    val agyNotInstalled: Boolean,
    val agyAuthInfo: ai.antigem.data.remote.AgyHubClient.AgyAuthInfo,
    val observedAgyAcpAccount: ai.antigem.data.agent.acp.AgyAcpAccount?,
    val agyAcpAccount: ai.antigem.data.agent.acp.AgyAcpAccount?,
    val agyHubEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val agySettingsEntry: ai.antigem.ui.agents.AgentStatusEntry?,
    val agySettingsAccountMatchesChat: Boolean,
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
    val openClaudeChatLogin: () -> Unit,
    val openClaudeSettings: (ai.antigem.ui.claude.ClaudeSettingsPage) -> Unit,
    val localRuntimeEntry: ai.antigem.ui.agents.AgentStatusEntry? = null,
    val dshRemote: Boolean = false,
    val ownerSetup: AgentStatusEntry? = null,
    val agentChoiceEntry: AgentStatusEntry? = null,
    val focusedRustAuth: ProviderAuthStatus? = null,
    val focusedRustPreflight: ai.antigem.data.session.PreflightProviderStatus? = null,
) {
    val openClaudeSetup: () -> Unit = { openClaudeSettings(ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) }

    fun engineStatus(mode: ChatAgentMode): ai.antigem.ui.agents.AgentStatusEntry? {
        if (ownerSetup != null) return ownerSetup
        if (localRuntimeEntry != null && !(mode.isDsh && dshRemote)) return localRuntimeEntry
        if (agentChoiceEntry != null) return agentChoiceEntry
        if (isAgyAcpChat && agyEntry?.requiresSetup == true) return agyEntry
        val raw = when (mode.nativeAgent) {
            AgentKind.AGY -> agyEntry
            AgentKind.CLAUDE -> claudeSessionEntry?.takeUnless { claudeChatState != claudeOwnerState && !serverRestarting }
            AgentKind.OPENCODE -> openCodeEntry
            AgentKind.CODEX -> codexSessionEntry
            AgentKind.DSH -> dshEntry
            null -> null
        } ?: return null
        val isRemote = AuthPreferences.isRemoteEndpoint() || (mode.isDsh && dshRemote)
        val filtered = raw.suppressStaleSignedOut(focusedRustAuth?.phase == AuthPhase.SIGNED_IN) ?: return null
        // In local Rust-hosted mode, CLIs wake transparently on send; never block the chat
        // screen with manual "offline / start server / restart" prompts. Only surface
        // actionable setup or login prompts (needsInstall, isSignedOut, or active sign-in).
        return if (isRemote || filtered.requiresSetup || (filtered.pending && filtered.action != null)) filtered else null
    }
}

/** Single-source Rust-auth precedence rule: suppresses stale legacy sign-in prompts once Rust confirms SIGNED_IN. */
internal fun AgentStatusEntry?.suppressStaleSignedOut(rustSignedIn: Boolean): AgentStatusEntry? =
    this?.takeUnless { rustSignedIn && it.isSignedOut && !it.needsInstall }

/** Shared Orca-style projector helper coercing local Rust-hosted offline states from preflight/auth evidence. */
internal fun <T> coerceRustBackedState(
    current: T,
    localRustHostRunning: Boolean,
    isOffline: Boolean,
    preflight: ai.antigem.data.session.PreflightProviderStatus?,
    auth: ProviderAuthStatus?,
    notInstalledState: T,
    readyFallbackState: T,
): T = if (!localRustHostRunning || !isOffline) {
    current
} else when {
    preflight?.binaryInstalled == false -> notInstalledState
    preflight?.binaryInstalled == true || auth?.phase == AuthPhase.SIGNED_IN -> readyFallbackState
    else -> current
}

@Composable
internal fun rememberChatAgentStatuses(
    viewModel: ChatViewModel,
    currentConv: ai.antigem.domain.model.Conversation?,
    mode: ChatAgentMode,
    selectedModelId: String,
    systemConnectionState: SystemConnectionState,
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
    val remoteRustCapable = !localEndpoint && (
        ai.antigem.data.local.RustPublicServices.hasSharedBridgeCapability(ai.antigem.data.session.AgclioSessionClient.CAPABILITY) ||
            ai.antigem.data.local.RustPublicServices.hasSharedBridgeCapability("server-managed-v1")
        )
    fun authFor(provider: ProviderId, ownsRoute: Boolean = true, runtimeId: String? = runtimeSelection.id) = if (localEndpoint) {
        val scoped = RustBridgeControlStore.currentAuthRow(rustAuthCatalog, provider, activeProfile, runtimeId)
        localChatAuthStatus(scoped, activeProfile, ownsRoute && currentConv?.isCloud != true)
    } else {
        remoteChatAuthStatus(rustAuthStatuses[provider], remoteRustCapable && ownsRoute && currentConv?.isCloud != true)
    }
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
    val dshRustAuth = authFor(ProviderId.DSH, !localEndpoint && !dshRemote)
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
    val openCodeChatState = openCodeState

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
            auth?.phase == AuthPhase.SIGNED_IN -> ai.antigem.data.agent.claude.ClaudeStatus.READY
            else -> state
        }
    val claudeOwnerState = when {
        !claudeBound -> claudeState
        claudeSessionOwner == null -> ai.antigem.data.agent.claude.ClaudeStatus.ERROR
        claudeSessionAccount != null -> claudeSessionAccount.state
        claudeForeignRuntime -> ai.antigem.data.agent.claude.ClaudeStatus.BRIDGE_OFFLINE
        else -> claudeState
    }
    // The profile catalog may describe a different native CLI home. The local
    // composer uses the account observation from its actual Claude runtime.
    val claudeChatAuth = claudeRustAuth.takeUnless {
        localEndpoint || usesClaudeByok || claudeBound && claudeSessionOwner != runtimeSelection.id
    }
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
    val agyRustAuth = authFor(ProviderId.AGY)
    val agyHubStatuses by LocalServerManager.agyHubStatuses.collectAsStateWithLifecycle()
    val agyRuntimeId = currentConv?.takeIf {
        mode.isAgy && !it.isCloud && it.acpProvider == null && !it.paseo
    }?.id?.let(viewModel.agyBackend::nativeRuntimeId) ?: runtimeSelection.id
    val agyConnection = if (localEndpoint) {
        localAgyHubConnection(
            LocalServerManager.rustHostConnection(),
            agyHubStatuses[agyRuntimeId],
            LocalServerManager.currentAgyHubRpcBinding(agyRuntimeId),
        )
    } else if (!ai.antigem.ui.agents.agyNotInstalled(systemConnectionState, agyCliInfo) &&
        agyRustAuth?.phase == AuthPhase.SIGNED_IN &&
        systemConnectionState.status in listOf(
            SystemStatus.OFFLINE, SystemStatus.UNAUTHENTICATED, SystemStatus.CHECKING_AUTH, SystemStatus.ERROR,
        )
    ) {
        SystemConnectionState.Connected(hubStatus = "online", isAuth = true, hasCsrfToken = true)
    } else systemConnectionState
    val agyNotInstalled = ai.antigem.ui.agents.agyNotInstalled(agyConnection, agyCliInfo)

    val serverRestarting = serverStatus is ai.antigem.data.local.LocalServerStatus.Starting ||
        serverStatus is ai.antigem.data.local.LocalServerStatus.Stopping
    val rustRestarting = rustHostStatus is ai.antigem.data.local.LocalServerStatus.Starting ||
        rustHostStatus is ai.antigem.data.local.LocalServerStatus.Stopping
    val nativeCodex = ai.antigem.data.local.RustCodexRuntime.managesLocal(context)
    val nativeOpenCode = ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(context)
    val currentRestarting = when {
        mode.isAcp -> false
        localEndpoint -> rustRestarting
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
        RustBridgeControlStore.markPendingAuthRefresh()
        ai.antigem.ui.components.openAgentSignInBrowser(context, url)
    }
    val startAgyAcpSignIn: () -> Unit = {
        if (!agyAcpSigningIn) {
            agyAcpSigningIn = true
            agyAcpLoginScope.launch {
                try {
                    val account = viewModel.signInAgyAcp(currentConv?.id)
                    if (account.state != "authenticated") {
                        val detail = account.verificationError?.takeIf { it.isNotBlank() }
                            ?: context.getString(R.string.agclio_chat_connection_agy_login_failed)
                        AppToastHelper.showToast(detail, ChatToastType.ERROR)
                    }
                } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                    AppToastHelper.showToast(timeout.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.agclio_chat_connection_agy_login_failed), ChatToastType.ERROR)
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
    val codexRustAuth = authFor(ProviderId.CODEX, !localEndpoint)
    val openCodeOwner = currentConv?.id?.takeIf { mode.isOpenCode }?.let(viewModel::openCodeNativeRuntimeId)
    val openCodeRustAuth = authFor(ProviderId.OPENCODE, openCodeOwner == null || openCodeOwner == runtimeSelection.id)
    val agyIsAcpRoute = isAgyAcpChat || (agyAcpMode && !(mode.isAgy && currentConv?.sessionId?.isNotBlank() == true))
    val selectedCodexState = when {
        codexState == ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED ||
            codexState == ai.antigem.data.agent.codex.CodexState.OUTDATED ||
            codexState == ai.antigem.data.agent.codex.CodexState.DISABLED -> codexState
        codexRustAuth.authBlock() == ChatAuthBlock.SIGN_IN -> ai.antigem.data.agent.codex.CodexState.SIGNED_OUT
        codexRustAuth.authBlock() == ChatAuthBlock.SIGNING_IN -> ai.antigem.data.agent.codex.CodexState.CHECKING
        codexRustAuth?.phase == AuthPhase.SIGNED_IN -> ai.antigem.data.agent.codex.CodexState.READY
        else -> codexState
    }
    // Local login admission belongs to the provider/runtime, not profile preflight.
    val focusedRustAuth = if (localEndpoint || currentConv?.acpProvider != null) null else when {
        mode.isAgy && !agyIsAcpRoute -> agyRustAuth
        mode.isClaude -> claudeChatAuth
        mode.isOpenCode -> openCodeRustAuth
        mode.isCodex && (codexOwner == null || codexInSelectedRuntime) -> codexRustAuth
        mode.isDsh -> dshRustAuth
        else -> null
    }
    val rustPreflight by RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    val chatAvailableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val hostPreflightOnAndroid = localEndpoint &&
        rustPreflight?.environment?.os.equals("android", ignoreCase = true)
    val expectedProfile = if (localEndpoint) activeProfile else "default"
    fun preflightFor(provider: ProviderId) = rustPreflight?.takeIf {
        expectedProfile != null && it.profile == expectedProfile
    }?.providers?.firstOrNull {
        it.provider.equals(provider.wire, ignoreCase = true)
    }?.let { row ->
        if (hostPreflightOnAndroid && row.binaryInstalled == false) row.copy(binaryInstalled = null) else row
    }
    val preflights = ProviderId.entries.associateWith(::preflightFor)
    val focusedPreflightProvider = if (currentConv?.acpProvider != null) null else when {
        mode.isAgy && !agyIsAcpRoute && agyRuntimeId == runtimeSelection.id -> ProviderId.AGY
        mode.isClaude && !claudeForeignRuntime -> ProviderId.CLAUDE
        mode.isOpenCode && (openCodeOwner == null || openCodeOwner == runtimeSelection.id) -> ProviderId.OPENCODE
        mode.isCodex && (codexOwner == null || codexInSelectedRuntime) -> ProviderId.CODEX
        mode.isDsh && !dshRemote -> ProviderId.DSH
        else -> null
    }
    val focusedRustPreflight = focusedPreflightProvider?.let(preflights::get)
    val localRustHostRunning = localEndpoint &&
        rustHostStatus is ai.antigem.data.local.LocalServerStatus.Running
    var agyWaking by remember { mutableStateOf(false) }
    val effectiveClaudeState = displayClaudeState(claudeState, claudeRustAuth).let { state ->
        coerceRustBackedState(
            current = state,
            localRustHostRunning = localRustHostRunning,
            isOffline = state == ai.antigem.data.agent.claude.ClaudeStatus.BRIDGE_OFFLINE,
            preflight = preflights[ProviderId.CLAUDE],
            auth = claudeRustAuth,
            notInstalledState = ai.antigem.data.agent.claude.ClaudeStatus.NOT_INSTALLED,
            readyFallbackState = ai.antigem.data.agent.claude.ClaudeStatus.READY,
        )
    }
    val effectiveOpenCodeState = coerceRustBackedState(
        current = openCodeChatState,
        localRustHostRunning = localRustHostRunning,
        isOffline = openCodeChatState == ai.antigem.data.agent.opencode.OpenCodeState.OFFLINE ||
            openCodeChatState == ai.antigem.data.agent.opencode.OpenCodeState.ERROR,
        preflight = preflights[ProviderId.OPENCODE],
        auth = openCodeRustAuth,
        notInstalledState = ai.antigem.data.agent.opencode.OpenCodeState.NOT_INSTALLED,
        readyFallbackState = ai.antigem.data.agent.opencode.OpenCodeState.INACTIVE,
    )
    val effectiveCodexState = coerceRustBackedState(
        current = selectedCodexState,
        localRustHostRunning = localRustHostRunning,
        isOffline = selectedCodexState == ai.antigem.data.agent.codex.CodexState.OFFLINE,
        preflight = preflights[ProviderId.CODEX],
        auth = codexRustAuth,
        notInstalledState = ai.antigem.data.agent.codex.CodexState.NOT_INSTALLED,
        readyFallbackState = ai.antigem.data.agent.codex.CodexState.INACTIVE,
    )
    val agyHubEntry = if (showAgyStatus) {
        ai.antigem.ui.agents.agyStatusEntry(
            state = agyConnection,
            rustAuthPhase = if (localEndpoint) null else when (agyRustAuth.authBlock()) {
                ChatAuthBlock.SIGNING_IN -> AuthPhase.SIGNING_IN
                ChatAuthBlock.SIGN_IN -> AuthPhase.SIGNED_OUT
                null -> null
            },
            authInfo = agyAuthInfo,
            isAuthBusy = isAuthBusy,
            inStartupGrace = isInitialGracePeriod || agyWaking,
            serverRestarting = if (localEndpoint) (rustRestarting || agyWaking) else serverRestarting,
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
                                    ai.antigem.data.local.LocalServerManager.prepareAgyChat(context, agyRuntimeId)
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
    // Account & CLI is selected-environment settings, not a foreign chat's owner.
    val agySettingsEntry = if (localEndpoint && showAgyStatus) {
        val selectedConnection = localAgyHubConnection(
            LocalServerManager.rustHostConnection(), agyHubStatuses[runtimeSelection.id],
            LocalServerManager.currentAgyHubRpcBinding(runtimeSelection.id),
        )
        ai.antigem.ui.agents.agyStatusEntry(
            state = selectedConnection,
            authInfo = agyAuthInfo.takeIf { agyRuntimeId == runtimeSelection.id } ?: ai.antigem.data.remote.AgyHubClient.AgyAuthInfo(),
            isAuthBusy = isAuthBusy,
            inStartupGrace = false,
            serverRestarting = rustRestarting || agyWaking,
            onSignIn = { viewModel.agyBackend.loginToAgyHub(runtimeSelection.id) },
            onCheckAuth = { viewModel.checkAgyAuthStatus(userInitiated = true) },
            onRetry = { viewModel.agyBackend.loginToAgyHub(runtimeSelection.id) },
            onRestartServer = null,
            notInstalled = ai.antigem.ui.agents.agyNotInstalled(selectedConnection, agyCliInfo),
            onInstall = { onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGY_CLI, agyUseAcp = false)) },
            allowOfflineLogin = runtimeSelection.isInstalled && agyCliInfo?.installed == true,
        )
    } else agyHubEntry
    val agyEntry = if (showAgyStatus) {
        if (agyIsAcpRoute) {
            val missing = preflights[ProviderId.AGY]?.binaryInstalled == false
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
            serverRestarting = if (localEndpoint) rustRestarting else serverRestarting,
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
            serverRestarting = if (localEndpoint) rustRestarting else serverRestarting,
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
            serverRestarting = if (localEndpoint) rustRestarting else serverRestarting,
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
        focusedRustPreflight = focusedRustPreflight,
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
        agyHubConnection = agyConnection,
        agyNotInstalled = agyNotInstalled,
        agyAuthInfo = agyAuthInfo,
        observedAgyAcpAccount = observedAgyAcpAccount,
        agyAcpAccount = agyAcpAccount,
        agyHubEntry = agyHubEntry,
        agySettingsEntry = agySettingsEntry,
        agySettingsAccountMatchesChat = !localEndpoint || agyRuntimeId == runtimeSelection.id,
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
        openClaudeChatLogin = openClaudeChatLogin,
        openClaudeSettings = openClaudeSettings,
        localRuntimeEntry = localRuntimeEntry,
    )
}

