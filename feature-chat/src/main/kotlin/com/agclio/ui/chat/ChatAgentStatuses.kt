package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedTools
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.remote.SystemConnectionState
import com.agclio.data.remote.SystemStatus
import com.agclio.data.remote.localAgyHubConnection
import com.agclio.data.session.AuthPhase
import com.agclio.data.agent.acp.AgyAcpAccountOwner
import com.agclio.data.agent.acp.visibleAgyAcpAccount
import com.agclio.data.agent.opencode.OpenCodeState
import com.agclio.data.agent.opencode.scopedOpenCodeStatus
import com.agclio.data.local.RustOpenCodeRuntime
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.ui.agents.AgentStatusAction
import com.agclio.ui.agents.AgentStatusEntry
import com.agclio.ui.settings.SettingsSection
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AppColors
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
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
    val section: com.agclio.ui.settings.SettingsSection? = null,
    val agyUseAcp: Boolean? = null,
    val agyConfigRuntimeId: String? = null,
    val agyConfigWorkspace: String? = null,
    val claudePage: com.agclio.ui.claude.ClaudeSettingsPage? = null,
    val openCodePage: com.agclio.ui.opencode.OpenCodeSettingsPage? = null,
    val codexPage: com.agclio.ui.codex.CodexSettingsPage? = null,
    val dshPage: com.agclio.ui.dsh.DshSettingsPage? = null,
    val returnToChat: Boolean = false,
)

@Composable
internal fun agyAcpStatusEntry(
    account: com.agclio.data.agent.acp.AgyAcpAccount?,
    overview: Boolean,
    signingIn: Boolean = false,
    onSignIn: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
): com.agclio.ui.agents.AgentStatusEntry {
    val ready = account?.verifiedSession == true || account?.state == "authenticated"
    val signedOut = account?.state == "unauthenticated"
    val action = when {
        signingIn -> null
        signedOut && onSignIn != null -> com.agclio.ui.agents.AgentStatusAction(stringResource(R.string.agclio_chat_connection_sign_in_again), onSignIn)
        onOpenSettings != null -> com.agclio.ui.agents.AgentStatusAction(stringResource(R.string.agclio_chat_connection_agy_account), onOpenSettings)
        else -> null
    }
    return com.agclio.ui.agents.AgentStatusEntry(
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
    val runtimeSelection: com.agclio.data.local.RuntimeEnvironment,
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
    val agyAuthInfo: com.agclio.data.remote.AgyHubClient.AgyAuthInfo,
    val observedAgyAcpAccount: com.agclio.data.agent.acp.AgyAcpAccount?,
    val agyAcpAccount: com.agclio.data.agent.acp.AgyAcpAccount?,
    val agyHubEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val agySettingsEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val agySettingsAccountMatchesChat: Boolean,
    val agyEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val claudeEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val claudeSessionEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val openCodeEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val codexEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val codexSessionEntry: com.agclio.ui.agents.AgentStatusEntry?,
    val dshEntry: com.agclio.ui.agents.AgentStatusEntry? = null,
    val dshRuntimeStatus: com.agclio.data.local.DshLocalRuntime.Status = com.agclio.data.local.DshLocalRuntime.Status(),
    val dshAccountState: com.agclio.data.agent.dsh.DshAccountManager.State = com.agclio.data.agent.dsh.DshAccountManager.State(),
    val dshConnected: Boolean = false,
    val dshModelsFailed: Boolean = false,
    val dshPendingApprovals: List<com.agclio.protocol.dsh.DshApprovalRequest> = emptyList(),
    val dshPendingQuestions: List<com.agclio.protocol.dsh.DshUserQuestionRequest> = emptyList(),
    val agentEntries: List<com.agclio.ui.agents.AgentStatusEntry>,
    val claudeModelsFailed: Boolean,
    val claudeState: com.agclio.data.agent.claude.ClaudeStatus,
    val claudeOwnerState: com.agclio.data.agent.claude.ClaudeStatus,
    val claudeChatState: com.agclio.data.agent.claude.ClaudeStatus,
    val claudeStatus: com.agclio.data.agent.claude.ClaudeCliStatus?,
    val claudePending: List<com.agclio.data.agent.claude.ClaudeTranscript.PendingPermission>,
    val openCodeState: com.agclio.data.agent.opencode.OpenCodeState,
    val openCodeChatState: com.agclio.data.agent.opencode.OpenCodeState,
    val openCodeStatus: com.agclio.data.agent.opencode.OpenCodeStatus?,
    val openCodeModelsFailed: Boolean,
    val openCodePending: List<com.agclio.data.agent.opencode.OpenCodeTranscript.Permission>,
    val codexState: com.agclio.data.agent.codex.CodexState,
    val codexEffectiveState: com.agclio.data.agent.codex.CodexState,
    val codexStatus: com.agclio.data.agent.codex.CodexStatus?,
    val codexAccount: com.agclio.data.agent.codex.CodexAccount?,
    val codexModelsFailed: Boolean,
    val openClaudeChatLogin: () -> Unit,
    val openClaudeSettings: (com.agclio.ui.claude.ClaudeSettingsPage) -> Unit,
    val localRuntimeEntry: com.agclio.ui.agents.AgentStatusEntry? = null,
    val dshRemote: Boolean = false,
    val ownerSetup: AgentStatusEntry? = null,
    val agentChoiceEntry: AgentStatusEntry? = null,
    val focusedRustAuth: ProviderAuthStatus? = null,
    val focusedRustSignedIn: Boolean = false,
    val focusedRustPreflight: com.agclio.data.session.PreflightProviderStatus? = null,
    val focusedRustNotInstalledEntry: com.agclio.ui.agents.AgentStatusEntry? = null,
) {
    val openClaudeSetup: () -> Unit = { openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.ACCOUNT) }

    fun engineStatus(mode: ChatAgentMode): com.agclio.ui.agents.AgentStatusEntry? {
        val isRemote = AuthPreferences.isRemoteEndpoint() || (mode.isDsh && dshRemote)
        if (ownerSetup != null) return ownerSetup
        if (!isRemote && localRuntimeEntry != null) return localRuntimeEntry
        if (agentChoiceEntry != null) return agentChoiceEntry
        if (isAgyAcpChat && agyEntry?.requiresSetup == true) return agyEntry
        val raw = when (mode.nativeAgent) {
            AgentKind.AGY -> agyEntry
            AgentKind.CLAUDE -> claudeSessionEntry?.takeUnless { claudeChatState != claudeOwnerState && !serverRestarting }
            AgentKind.OPENCODE -> openCodeEntry
            AgentKind.CODEX -> codexSessionEntry
            AgentKind.DSH -> dshEntry
            null -> null
        }
        val reconciled = raw
            .applyRustBinaryPreflight(focusedRustPreflight?.binaryInstalled, focusedRustNotInstalledEntry)
            .suppressStaleSignedOut(focusedRustSignedIn || focusedRustAuth?.phase == AuthPhase.SIGNED_IN)
            ?: return null
        // In local Rust-hosted mode, CLIs wake transparently on send; never block the chat
        // screen with manual "offline / start server / restart" prompts. Only surface
        // actionable setup or login prompts (needsInstall, isSignedOut, or active sign-in).
        return if (isRemote || reconciled.requiresSetup || (reconciled.pending && reconciled.action != null)) reconciled else null
    }
}

/** An auth receipt can report signed-out/sign-in, never manufacture native connectivity. */
internal fun projectCodexAccountState(
    state: com.agclio.data.agent.codex.CodexState,
    auth: ProviderAuthStatus?,
): com.agclio.data.agent.codex.CodexState {
    return when {
        state == com.agclio.data.agent.codex.CodexState.NOT_INSTALLED ||
            state == com.agclio.data.agent.codex.CodexState.OUTDATED ||
            state == com.agclio.data.agent.codex.CodexState.DISABLED -> state
        auth.authBlock() == ChatAuthBlock.SIGN_IN -> com.agclio.data.agent.codex.CodexState.SIGNED_OUT
        auth.authBlock() == ChatAuthBlock.SIGNING_IN -> com.agclio.data.agent.codex.CodexState.CHECKING
        else -> state
    }
}

/** Single-source Rust-auth precedence rule: suppresses stale legacy sign-in prompts once Rust confirms SIGNED_IN. */
internal fun AgentStatusEntry?.suppressStaleSignedOut(rustSignedIn: Boolean): AgentStatusEntry? =
    this?.takeUnless { rustSignedIn && it.isSignedOut && !it.needsInstall }

/** Single-source Rust binary-preflight rule: Rust's zero-subprocess rootfs stat overrides stale install flags. */
internal fun AgentStatusEntry?.applyRustBinaryPreflight(
    binaryInstalled: Boolean?,
    notInstalledFallback: AgentStatusEntry?,
): AgentStatusEntry? = when (binaryInstalled) {
    true -> this?.takeUnless { it.needsInstall }
    false -> when {
        this?.pending == true -> this
        this?.needsInstall == true -> this
        else -> notInstalledFallback ?: this
    }
    null -> this
}

@Composable
internal fun rememberChatAgentStatuses(
    viewModel: ChatViewModel,
    currentConv: com.agclio.domain.model.Conversation?,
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
    val openCodeReceipts by viewModel.openCodeBackend.statusReceipts.collectAsStateWithLifecycle()
    val openCodeBindingRevision by RustOpenCodeRuntime.bindingRevision.collectAsStateWithLifecycle()
    val openCodeModelsError = if (mode.isOpenCode) viewModel.openCodeChatModelsError.collectAsStateWithLifecycle().value else null
    val codexState by viewModel.codexState.collectAsStateWithLifecycle()
    val codexStatus by viewModel.codexStatus.collectAsStateWithLifecycle()
    val codexAccount by viewModel.codexAccount.collectAsStateWithLifecycle()
    val codexModelsError = if (mode.isCodex) viewModel.codexModelsError.collectAsStateWithLifecycle().value else null
    val focusedCodexAccount = if (mode.isCodex) viewModel.codexFocusedNativeAccount.collectAsStateWithLifecycle().value else null
    val runtimeSelection by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val localEndpoint = !AuthPreferences.isRemoteEndpoint()
    val activeProfile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }
        .collectAsStateWithLifecycle(initialValue = remember(context) { AgentPersistentStorage.activeProfileOrNull(context) })
    val rustAuthCatalog by RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val rustAuthStatuses = RustBridgeControlStore.currentAuthRows(rustAuthCatalog)
    val remoteRustCapable = !localEndpoint && (
        com.agclio.data.local.RustPublicServices.hasSharedBridgeCapability(com.agclio.data.session.AgclioSessionClient.CAPABILITY) ||
            com.agclio.data.local.RustPublicServices.hasSharedBridgeCapability("server-managed-v1")
        )
    fun authFor(provider: ProviderId, ownsRoute: Boolean = true, runtimeId: String? = runtimeSelection.id) = if (localEndpoint) {
        val scoped = RustBridgeControlStore.currentAuthRow(rustAuthCatalog, provider, activeProfile, runtimeId)
        localChatAuthStatus(scoped, activeProfile, ownsRoute && currentConv?.isCloud != true, runtimeId)
    } else {
        remoteChatAuthStatus(rustAuthStatuses[provider], remoteRustCapable && ownsRoute && currentConv?.isCloud != true)
    }
    val statusActionScope = rememberCoroutineScope()
    val localRestartHost: (() -> Unit)? = if (localEndpoint) {
        {
            statusActionScope.launch {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.agclio.data.local.LocalServerManager.prepareLocalChatHost(context)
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
        ?: com.agclio.data.local.DshLocalRuntime.Status()
    val observedDshAccount by viewModel.dshChatAccountState.collectAsStateWithLifecycle()
    val dshRustAuth = authFor(ProviderId.DSH, !dshRemote)
    val dshAccountState = when (dshRustAuth.authBlock()) {
        ChatAuthBlock.SIGNING_IN -> observedDshAccount.copy(phase = com.agclio.data.agent.dsh.DshAccountManager.Phase.SIGNING_IN, profile = null)
        ChatAuthBlock.SIGN_IN -> observedDshAccount.copy(phase = com.agclio.data.agent.dsh.DshAccountManager.Phase.SIGNED_OUT, profile = null)
        null -> if (dshRustAuth?.phase == AuthPhase.SIGNED_IN && !observedDshAccount.signingIn) {
            observedDshAccount.copy(phase = com.agclio.data.agent.dsh.DshAccountManager.Phase.SIGNED_IN)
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
        if (mode.isDsh) viewModel.refreshAgentModelsForChat(AgentKind.DSH, dshRuntimeReady = true)
    }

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
    val claudeRustAuth = authFor(ProviderId.CLAUDE, runtimeId = claudeSessionOwner ?: runtimeSelection.id)
    val usesClaudeByok = mode.isClaude && com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(selectedModelId).isNotEmpty()
    val claudeOwnerState = when {
        !claudeBound -> claudeState
        claudeSessionOwner == null -> com.agclio.data.agent.claude.ClaudeStatus.ERROR
        claudeSessionAccount != null -> claudeSessionAccount.state
        claudeForeignRuntime -> com.agclio.data.agent.claude.ClaudeStatus.BRIDGE_OFFLINE
        else -> claudeState
    }
    // The profile catalog may describe a different native CLI home. The local
    // composer uses the account observation from its actual Claude runtime.
    val claudeChatAuth = claudeRustAuth.takeUnless {
        usesClaudeByok || claudeBound && claudeSessionOwner != runtimeSelection.id
    }
    val claudeChatState = projectClaudeOwnerState(claudeOwnerState, claudeChatAuth, usesClaudeByok)
    val openClaudeChatLogin = {
        if (claudeForeignRuntime) AppToastHelper.showToast(
            context.getString(R.string.agclio_chat_connection_claude_login_in_runtime, claudeSessionOwner ?: context.getString(R.string.agclio_chat_connection_unknown_runtime)),
            ChatToastType.INFO
        ) else onShowClaudeLogin()
    }
    val openClaudeSettings: (com.agclio.ui.claude.ClaudeSettingsPage) -> Unit = { page ->
        onOpenSettings(ChatSettingsRequest(claudePage = page))
    }

    val agyAuthInfo by viewModel.agyAuthInfo.collectAsStateWithLifecycle()
    val isAuthBusy by viewModel.isAuthBusy.collectAsStateWithLifecycle()
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    val hasChosenAgents by viewModel.hasChosenAgents.collectAsStateWithLifecycle()
    val isApplyingAgents by viewModel.isApplyingAgents.collectAsStateWithLifecycle()
    val serverStatus by com.agclio.data.local.LocalServerManager.status.collectAsStateWithLifecycle()
    val rustHostStatus by com.agclio.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val agyCliInfo by com.agclio.data.remote.BridgeInfo.agyCli.collectAsStateWithLifecycle()
    val agyHubStatuses by LocalServerManager.agyHubStatuses.collectAsStateWithLifecycle()
    val agyRuntimeId = currentConv?.takeIf {
        mode.isAgy && !it.isCloud && it.acpProvider == null
    }?.id?.let(viewModel.agyBackend::nativeRuntimeId) ?: runtimeSelection.id
    val agyRustAuth = authFor(ProviderId.AGY, runtimeId = agyRuntimeId)
    val agyConnection = if (localEndpoint) {
        localAgyHubConnection(
            LocalServerManager.rustHostConnection(),
            agyHubStatuses[agyRuntimeId],
            LocalServerManager.currentAgyHubRpcBinding(agyRuntimeId),
        )
    } else systemConnectionState // A remote account receipt is not a live Hub/CSRF connection.
    val agyNotInstalled = com.agclio.ui.agents.agyNotInstalled(agyConnection, agyCliInfo)

    val serverRestarting = serverStatus is com.agclio.data.local.LocalServerStatus.Starting ||
        serverStatus is com.agclio.data.local.LocalServerStatus.Stopping
    val rustRestarting = rustHostStatus is com.agclio.data.local.LocalServerStatus.Starting ||
        rustHostStatus is com.agclio.data.local.LocalServerStatus.Stopping
    val nativeCodex = com.agclio.data.local.RustCodexRuntime.managesLocal(context)
    val nativeOpenCode = com.agclio.data.local.RustOpenCodeRuntime.managesLocal(context)
    val currentRestarting = when {
        mode.isAcp -> false
        localEndpoint -> rustRestarting
        else -> serverRestarting
    }
    val selectedAgyAcpMode = !AuthPreferences.isRemoteEndpoint() &&
        com.agclio.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp"
    // The new-chat transport preference does not override an existing
    // conversation, including an unsent native Hub draft.
    val agyAcpMode = if (currentConv != null) currentConv.acpProvider == "agy" else selectedAgyAcpMode
    val cachedAgyAcpAccount by viewModel.observedAgyAcpAccount.collectAsStateWithLifecycle()
    val observedAgyAcpAccount = activeProfile?.takeIf { localEndpoint }?.let { profile ->
        val owner = AgyAcpAccountOwner(profile, runtimeSelection.id, RustBridgeControlStore.authProjectionScope())
        visibleAgyAcpAccount(owner, cachedAgyAcpAccount, authFor(ProviderId.AGY))
    }
    val agyAcpLoginUrl by viewModel.observedAgyAcpLoginUrl.collectAsStateWithLifecycle()
    var agyAcpSigningIn by remember { mutableStateOf(false) }
    val agyAcpLoginScope = rememberCoroutineScope()
    LaunchedEffect(agyAcpSigningIn, agyAcpLoginUrl) {
        val url = agyAcpLoginUrl?.takeIf { agyAcpSigningIn && it.isNotBlank() } ?: return@LaunchedEffect
        RustBridgeControlStore.markPendingAuthRefresh()
        com.agclio.ui.components.openAgentSignInBrowser(context, url)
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
    val codexRustAuth = authFor(ProviderId.CODEX, true)
    val openCodeOwner = currentConv?.id?.takeIf { mode.isOpenCode }?.let(viewModel::openCodeNativeRuntimeId)
    val historicalOpenCode = localEndpoint && mode.isOpenCode && currentConv?.id?.takeIf { it.isNotBlank() }?.let {
        !viewModel.openCodeBackend.rustBackend.isDraft(it)
    } == true
    val foreignOpenCode = localEndpoint && (openCodeOwner?.let { it != runtimeSelection.id } ?: historicalOpenCode)
    val selectedOpenCode = remember(openCodeReceipts, openCodeBindingRevision, runtimeSelection.id, activeProfile, rustHostStatus, rustAuthCatalog, localEndpoint) {
        scopedOpenCodeStatus(openCodeReceipts, viewModel.openCodeBackend.statusOwner(runtimeSelection.id))
    }
    val focusedOpenCode = remember(selectedOpenCode, openCodeOwner, foreignOpenCode, openCodeReceipts, openCodeBindingRevision, activeProfile, rustHostStatus, rustAuthCatalog) {
        if (foreignOpenCode) openCodeOwner?.let { scopedOpenCodeStatus(openCodeReceipts, viewModel.openCodeBackend.statusOwner(it)) } else selectedOpenCode
    }
    val openCodeState = selectedOpenCode?.state ?: OpenCodeState.OFFLINE
    val openCodeStatus = selectedOpenCode?.status
    val openCodeChatState = focusedOpenCode?.state ?: OpenCodeState.OFFLINE
    val openCodeRustAuth = if (foreignOpenCode && openCodeOwner == null) null else authFor(ProviderId.OPENCODE, runtimeId = openCodeOwner ?: runtimeSelection.id)
    val agyIsAcpRoute = agyAcpMode
    val selectedCodexState = projectCodexAccountState(codexState, codexRustAuth)
    val scopedProviderRustAuth = if (currentConv?.acpProvider != null) null else when {
        mode.isAgy && !agyIsAcpRoute -> agyRustAuth
        mode.isClaude -> claudeChatAuth
        mode.isOpenCode -> openCodeRustAuth
        mode.isCodex && (codexOwner == null || codexInSelectedRuntime) -> codexRustAuth
        mode.isDsh -> dshRustAuth
        else -> null
    }
    // Local login admission belongs to the provider/runtime, not profile preflight.
    val focusedRustAuth = if (localEndpoint) null else scopedProviderRustAuth
    val focusedRustSignedIn = scopedProviderRustAuth?.phase == AuthPhase.SIGNED_IN
    val rustPreflight by RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    val chatAvailableModels by viewModel.availableModels.collectAsStateWithLifecycle()
    val hostPreflightOnAndroid = localEndpoint &&
        rustPreflight?.environment?.os.equals("android", ignoreCase = true)
    val expectedProfile = if (localEndpoint) activeProfile?.removePrefix("shared:") else "default"
    fun preflightFor(provider: ProviderId) = rustPreflight?.takeIf { resp ->
        expectedProfile != null && resp.profile == expectedProfile &&
            (!localEndpoint || resp.runtimeId == null || resp.runtimeId == runtimeSelection.id)
    }?.providers?.firstOrNull {
        it.provider.equals(provider.wire, ignoreCase = true)
    }?.let { row ->
        if (hostPreflightOnAndroid && rustPreflight?.runtimeId == null && row.binaryInstalled == false) {
            row.copy(binaryInstalled = null)
        } else row
    }
    val preflights = ProviderId.entries.associateWith(::preflightFor)
    val focusedPreflightProvider = if (currentConv?.acpProvider != null) null else when {
        mode.isAgy && !agyIsAcpRoute && agyRuntimeId == runtimeSelection.id -> ProviderId.AGY
        mode.isClaude && !claudeForeignRuntime -> ProviderId.CLAUDE
        mode.isOpenCode && !foreignOpenCode -> ProviderId.OPENCODE
        mode.isCodex && (codexOwner == null || codexInSelectedRuntime) -> ProviderId.CODEX
        mode.isDsh && !dshRemote -> ProviderId.DSH
        else -> null
    }
    val focusedRustPreflight = focusedPreflightProvider?.let(preflights::get)
    var agyWaking by remember { mutableStateOf(false) }
    // Native service availability and installed binaries are distinct evidence.
    val effectiveClaudeState = projectClaudeOwnerState(claudeState, claudeRustAuth, usesClaudeByok)
    val effectiveCodexState = selectedCodexState
    val agyHubEntry = if (showAgyStatus) {
        com.agclio.ui.agents.agyStatusEntry(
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
                                    com.agclio.data.local.LocalServerManager.prepareLocalChatHost(context)
                                    com.agclio.data.local.LocalServerManager.prepareAgyChat(context, agyRuntimeId)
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
        com.agclio.ui.agents.agyStatusEntry(
            state = selectedConnection,
            authInfo = agyAuthInfo.takeIf { agyRuntimeId == runtimeSelection.id } ?: com.agclio.data.remote.AgyHubClient.AgyAuthInfo(),
            isAuthBusy = isAuthBusy,
            inStartupGrace = false,
            serverRestarting = rustRestarting || agyWaking,
            onSignIn = { viewModel.agyBackend.loginToAgyHub(runtimeSelection.id) },
            onCheckAuth = { viewModel.checkAgyAuthStatus(userInitiated = true) },
            onRetry = { viewModel.agyBackend.loginToAgyHub(runtimeSelection.id) },
            onRestartServer = null,
            notInstalled = com.agclio.ui.agents.agyNotInstalled(selectedConnection, agyCliInfo),
            onInstall = { onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGY_CLI, agyUseAcp = false)) },
            allowOfflineLogin = true,
        )
    } else agyHubEntry
    val agyEntry = if (showAgyStatus) {
        if (agyIsAcpRoute) {
            agyAcpStatusEntry(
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
        com.agclio.ui.agents.claudeStatusEntry(
            state = effectiveClaudeState,
            status = claudeStatus,
            error = claudeStatusError,
            serverRestarting = if (localEndpoint) rustRestarting else serverRestarting,
            onSignIn = onShowClaudeLogin,
            onSetup = { openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.ACCOUNT) },
            onRestartServer = localRestartHost,
            onRetry = { viewModel.refreshClaudeAccountStatus() },
            authStatus = claudeRustAuth,
        )
    } else null
    val claudeSessionEntry = if (claudeBound) com.agclio.ui.agents.claudeStatusEntry(
        state = claudeChatState, status = claudeSessionAccount?.status,
        error = claudeSessionAccount?.error ?: if (claudeSessionOwner == null) stringResource(R.string.agclio_chat_connection_claude_runtime_unknown) else null,
        serverRestarting = false,
        onSignIn = openClaudeChatLogin,
        onSetup = { openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.ACCOUNT) },
        onRestartServer = localRestartHost, onRetry = { viewModel.refreshClaudeChatAccount() },
        authStatus = claudeChatAuth,
    ) else claudeEntry
    val openCodeEntry = if (mode.isOpenCode || AgentKind.OPENCODE in enabledAgents) {
        com.agclio.ui.agents.openCodeStatusEntry(
            state = openCodeChatState,
            status = focusedOpenCode?.status,
            serverRestarting = if (localEndpoint) rustRestarting else serverRestarting,
            onSetup = {
                onOpenSettings(ChatSettingsRequest(openCodePage = com.agclio.ui.opencode.OpenCodeSettingsPage.SERVER))
            },
            onRestartServer = localRestartHost,
            onRetry = { viewModel.retryAgentConnections(AgentKind.OPENCODE) },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(openCodePage = com.agclio.ui.opencode.OpenCodeSettingsPage.SERVER))
            },
            authStatus = openCodeRustAuth,
        )
    } else null
    val codexEntry = if (mode.isCodex || AgentKind.CODEX in enabledAgents) {
        com.agclio.ui.agents.codexStatusEntry(
            state = effectiveCodexState,
            status = codexStatus,
            account = codexAccount,
            serverRestarting = if (localEndpoint) rustRestarting else serverRestarting,
            onSetup = {
                onOpenSettings(ChatSettingsRequest(codexPage = com.agclio.ui.codex.CodexSettingsPage.SERVER))
            },
            onSignIn = {
                onOpenSettings(ChatSettingsRequest(
                    section = com.agclio.ui.settings.SettingsSection.CODEX_PAGE,
                    codexPage = com.agclio.ui.codex.CodexSettingsPage.ACCOUNT
                ))
            },
            onRestartServer = localRestartHost,
            onRetry = { viewModel.retryAgentConnections(AgentKind.CODEX) },
            onOpenSettings = {
                onOpenSettings(ChatSettingsRequest(
                    section = com.agclio.ui.settings.SettingsSection.CODEX_PAGE,
                    codexPage = com.agclio.ui.codex.CodexSettingsPage.ACCOUNT
                ))
            },
            authStatus = codexRustAuth,
        )
    } else null
    val openOwnerSettings = {
        onOpenSettings(ChatSettingsRequest(section = SettingsSection.SERVERS))
    }
    val codexSessionEntry = if (codexOwner != null && !codexInSelectedRuntime) {
        com.agclio.ui.agents.codexStatusEntry(
            state = scopedCodexState ?: com.agclio.data.agent.codex.CodexState.OFFLINE,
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
    val linuxStates by com.agclio.data.local.LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val currentLinuxInstall = com.agclio.data.local.LinuxTerminalRuntime.entries.firstOrNull { "app:linux:${it.container}" == runtimeSelection.id }?.let { linuxStates[it] }
    val isLocalRuntimeMissing = localEndpoint && currentConv?.isCloud != true && !(mode.isDsh && dshRemote) && !foreignOpenCode && (!runtimeSelection.isInstalled || !runtimeSelection.supportsStdio)
    val openRuntimeSetup = { onOpenSettings(ChatSettingsRequest(section = SettingsSection.SERVERS)) }
    val openDshAccountSettings = { onOpenSettings(ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.DSH_PAGE, dshPage = com.agclio.ui.dsh.DshSettingsPage.ACCOUNT)) }
    val openDshServerSettings = { onOpenSettings(ChatSettingsRequest(section = com.agclio.ui.settings.SettingsSection.DSH_PAGE, dshPage = com.agclio.ui.dsh.DshSettingsPage.SERVER)) }
    val dshEntry = if (mode.isDsh || AgentKind.DSH in enabledAgents) {
        com.agclio.ui.agents.dshStatusEntry(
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
    val localRuntimeEntry: com.agclio.ui.agents.AgentStatusEntry? = if (isLocalRuntimeMissing) {
        val busy = currentLinuxInstall?.phase?.busy == true; val pct = currentLinuxInstall?.percent ?: 0
        val agentTitle = when (mode.nativeAgent) { AgentKind.AGY -> "Antigravity"; AgentKind.CLAUDE -> "Claude Code"; AgentKind.OPENCODE -> "OpenCode"; AgentKind.CODEX -> "Codex"; AgentKind.DSH -> "DeepSeek Harness"; null -> "Agclio" }
        AgentStatusEntry(
            agent = mode.nativeAgent ?: AgentKind.AGY,
            label = stringResource(if (busy) R.string.agclio_chat_connection_runtime_installing else R.string.agclio_chat_connection_runtime_missing),
            color = if (busy) MaterialTheme.colorScheme.onSurfaceVariant else AppColors.warning,
            detail = if (busy) (if (pct > 0) stringResource(R.string.agclio_chat_connection_runtime_initialize_progress, pct) else stringResource(R.string.agclio_chat_connection_runtime_initialize)) else stringResource(R.string.agclio_chat_connection_runtime_required, agentTitle),
            action = AgentStatusAction(stringResource(if (busy) R.string.agclio_chat_connection_runtime_progress else R.string.agclio_chat_connection_runtime_install), openRuntimeSetup),
            secondaryAction = if (!busy) AgentStatusAction(stringResource(R.string.agclio_chat_connection_connect_remote), openRuntimeSetup) else null,
            pending = busy, isReady = false, needsInstall = !busy,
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
    val ownerSetup = foreignEntry?.takeIf { it.requiresSetup }?.copy(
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
    val agentChoiceEntry = if (localRuntimeEntry == null && !hasChosenAgents && currentConv?.acpProvider == null) AgentStatusEntry(
        agent = AgentKind.AGY, label = stringResource(R.string.main_ui_choose_your_agents), color = AppColors.warning,
        detail = stringResource(R.string.agent_management_choose_first),
        action = AgentStatusAction(stringResource(R.string.agent_management_open)) { onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGENTS)) },
        isReady = false
    ) else null
    val focusedRustNotInstalledEntry: com.agclio.ui.agents.AgentStatusEntry? =
        if (focusedRustPreflight?.binaryInstalled == false) {
            when (focusedPreflightProvider) {
                ProviderId.DSH -> com.agclio.ui.agents.AgentStatusEntry(
                    agent = AgentKind.DSH,
                    label = stringResource(R.string.android_dev_screen_not_installed),
                    color = AppColors.warning,
                    detail = stringResource(R.string.agclio_setup_install_detail, "DeepSeek"),
                    action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install), openDshServerSettings),
                    needsInstall = true,
                )
                ProviderId.CODEX -> com.agclio.ui.agents.AgentStatusEntry(
                    agent = AgentKind.CODEX,
                    label = stringResource(R.string.android_dev_screen_not_installed),
                    color = AppColors.warning,
                    detail = stringResource(R.string.agclio_setup_install_detail, "Codex"),
                    action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install)) {
                        onOpenSettings(ChatSettingsRequest(codexPage = com.agclio.ui.codex.CodexSettingsPage.SERVER))
                    },
                    needsInstall = true,
                )
                ProviderId.OPENCODE -> com.agclio.ui.agents.AgentStatusEntry(
                    agent = AgentKind.OPENCODE,
                    label = stringResource(R.string.android_dev_screen_not_installed),
                    color = AppColors.warning,
                    detail = stringResource(R.string.agclio_setup_install_detail, "OpenCode"),
                    action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install)) {
                        onOpenSettings(ChatSettingsRequest(openCodePage = com.agclio.ui.opencode.OpenCodeSettingsPage.SERVER))
                    },
                    needsInstall = true,
                )
                ProviderId.CLAUDE -> com.agclio.ui.agents.AgentStatusEntry(
                    agent = AgentKind.CLAUDE,
                    label = stringResource(R.string.android_dev_screen_not_installed),
                    color = AppColors.warning,
                    detail = stringResource(R.string.agclio_setup_install_detail, "Claude Code"),
                    action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install)) {
                        openClaudeSettings(com.agclio.ui.claude.ClaudeSettingsPage.ACCOUNT)
                    },
                    needsInstall = true,
                )
                ProviderId.AGY -> com.agclio.ui.agents.AgentStatusEntry(
                    agent = AgentKind.AGY,
                    label = stringResource(R.string.upgrade_201_agy_not_installed),
                    color = AppColors.warning,
                    detail = stringResource(R.string.agclio_setup_install_detail, "Antigravity"),
                    action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install)) {
                        onOpenSettings(ChatSettingsRequest(section = SettingsSection.AGY_CLI, agyUseAcp = false))
                    },
                    needsInstall = true,
                )
                else -> null
            }
        } else null
    return ChatAgentStatuses(
        agentChoiceEntry = agentChoiceEntry,
        focusedRustAuth = focusedRustAuth,
        focusedRustSignedIn = focusedRustSignedIn,
        focusedRustPreflight = focusedRustPreflight,
        focusedRustNotInstalledEntry = focusedRustNotInstalledEntry,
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
            scopedCodexState ?: com.agclio.data.agent.codex.CodexState.OFFLINE
        } else selectedCodexState,
        codexStatus = codexStatus,
        codexAccount = codexAccount,
        codexModelsFailed = codexModelsError != null,
        openClaudeChatLogin = openClaudeChatLogin,
        openClaudeSettings = openClaudeSettings,
        localRuntimeEntry = localRuntimeEntry,
    )
}

