package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.agent.dsh.DshAccountManager
import ai.antigem.data.agent.claude.ClaudeCliStatus
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.agent.opencode.OpenCodeState
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.data.remote.SystemStatus
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AppColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource

@Composable
private fun statusColor(status: SystemStatus): Color = when (status) {
    SystemStatus.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    SystemStatus.STARTING, SystemStatus.ACQUIRING_CSRF, SystemStatus.CHECKING_AUTH -> MaterialTheme.colorScheme.onSurfaceVariant
    SystemStatus.UNAUTHENTICATED -> AppColors.warning
    SystemStatus.READY -> AppColors.success
    SystemStatus.ERROR -> AppColors.danger
}

@Composable
internal fun agentStatusColor(status: ClaudeStatus): Color = when (status) {
    ClaudeStatus.BRIDGE_OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    ClaudeStatus.CHECKING, ClaudeStatus.SIGNING_IN -> MaterialTheme.colorScheme.onSurfaceVariant
    ClaudeStatus.BRIDGE_OUTDATED, ClaudeStatus.NOT_INSTALLED, ClaudeStatus.SIGNED_OUT -> AppColors.warning
    ClaudeStatus.READY -> AppColors.success
    ClaudeStatus.ERROR -> AppColors.danger
}

@Composable
internal fun agentStatusColor(status: OpenCodeState): Color = when (status) {
    OpenCodeState.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    OpenCodeState.INACTIVE -> AppColors.success
    OpenCodeState.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
    OpenCodeState.DISABLED, OpenCodeState.OUTDATED, OpenCodeState.NOT_INSTALLED -> AppColors.warning
    OpenCodeState.READY -> AppColors.success
    OpenCodeState.ERROR -> AppColors.danger
}

@Composable
internal fun agentStatusColor(status: CodexState): Color = when (status) {
    CodexState.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    CodexState.INACTIVE -> AppColors.success
    CodexState.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
    CodexState.DISABLED, CodexState.OUTDATED, CodexState.NOT_INSTALLED, CodexState.SIGNED_OUT -> AppColors.warning
    CodexState.READY -> AppColors.success
    CodexState.ERROR -> AppColors.danger
}

@Composable
fun agyStatusEntry(
    state: SystemConnectionState,
    authInfo: AgyHubClient.AgyAuthInfo,
    isAuthBusy: Boolean,
    inStartupGrace: Boolean,
    serverRestarting: Boolean,
    onSignIn: () -> Unit,
    onCheckAuth: () -> Unit,
    onRetry: () -> Unit,
    onRestartServer: (() -> Unit)?,
    notInstalled: Boolean = false,
    onInstall: () -> Unit = {},
    onOpenSettings: (() -> Unit)? = null,
    rustAuthPhase: AuthPhase? = null,
): AgentStatusEntry {
    val status = state.status
    val defaultColor = statusColor(status)
    fun entry(
        label: String,
        color: Color = defaultColor,
        detail: String? = null,
        action: AgentStatusAction? = null,
        pending: Boolean = false,
        secondaryAction: AgentStatusAction? = null
    ) = AgentStatusEntry(
        AgentKind.AGY, label, color, detail, action, pending,
        isReady = status == SystemStatus.READY && !pending && !notInstalled && rustAuthPhase != AuthPhase.SIGNED_OUT && rustAuthPhase != AuthPhase.SIGNING_IN,
        needsInstall = notInstalled && !pending,
        secondaryAction = secondaryAction
    )
    val settingsAction = onOpenSettings?.let { AgentStatusAction(stringResource(R.string.agclio_codex_settings_open_settings), it) }
    return when {
        serverRestarting -> entry(stringResource(R.string.main_ui_restarting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
        isAuthBusy || rustAuthPhase == AuthPhase.SIGNING_IN -> entry(stringResource(R.string.claude_settings_screen_signing_in), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_finish_signing_in_with_google_in_your), AgentStatusAction(stringResource(R.string.android_dev_screen_check), onCheckAuth), pending = true)
        status == SystemStatus.OFFLINE && inStartupGrace -> entry(stringResource(R.string.main_ui_starting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_starting_the_local_server), pending = true)
        notInstalled -> entry(stringResource(R.string.upgrade_201_agy_not_installed), color = AppColors.warning, detail = stringResource(R.string.agclio_setup_install_detail, "Antigravity"), action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install), onInstall))
        rustAuthPhase == AuthPhase.SIGNED_OUT -> entry(
            stringResource(R.string.main_ui_sign_in_required), AppColors.warning,
            detail = stringResource(R.string.main_ui_sign_in_with_google_to_chat_with),
            action = AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn),
        ).copy(isSignedOut = true)
        status == SystemStatus.OFFLINE && state is SystemConnectionState.Connected -> entry(
            stringResource(R.string.settings_offline),
            detail = stringResource(R.string.main_ui_the_antigravity_hub_is_stopped),
            action = onRestartServer?.let { AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), it) },
            secondaryAction = settingsAction
        )
        status == SystemStatus.OFFLINE -> entry(
            stringResource(R.string.settings_offline),
            detail = stringResource(R.string.main_ui_the_local_server_is_not_running),
            action = onRestartServer?.let { AgentStatusAction(stringResource(R.string.servers_settings_screen_start), it) },
            secondaryAction = settingsAction
        )
        status == SystemStatus.STARTING -> entry(stringResource(R.string.main_ui_starting), detail = stringResource(R.string.main_ui_the_antigravity_hub_is_starting), pending = true)
        status == SystemStatus.ACQUIRING_CSRF -> entry(stringResource(R.string.notification_connecting), detail = stringResource(R.string.main_ui_getting_a_session_token_from_the_hub), pending = true)
        status == SystemStatus.CHECKING_AUTH -> entry(stringResource(R.string.main_ui_checking_sign_in), pending = true)
        status == SystemStatus.UNAUTHENTICATED -> entry(
            stringResource(R.string.main_ui_sign_in_required),
            detail = stringResource(R.string.main_ui_sign_in_with_google_to_chat_with),
            action = AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn)
        ).copy(isSignedOut = true)
        status == SystemStatus.READY -> entry(
            stringResource(R.string.main_ui_ready),
            detail = listOf(authInfo.email, authInfo.userTier.ifBlank { authInfo.planName })
                .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null }
        )
        else -> entry(
            stringResource(R.string.markdown_content_error),
            detail = (state as? SystemConnectionState.Connected)?.error ?: (state as? SystemConnectionState.Error)?.message,
            action = if (state is SystemConnectionState.Connected) onRestartServer?.let { AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), it) } else AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry),
            secondaryAction = settingsAction
        )
    }
}

/** True when the hub reports that its agy CLI is missing (both ERROR and OFFLINE states). */
fun agyNotInstalled(state: SystemConnectionState, cli: ai.antigem.data.remote.BridgeInfo.AgyCli?): Boolean =
    (state.status == SystemStatus.ERROR || state.status == SystemStatus.OFFLINE) &&
        ((state as? SystemConnectionState.Connected)?.error?.startsWith("agy is not installed") == true || cli?.installed == false)

internal enum class AuthErrorDiagnostic { REVOKED_OR_EXPIRED, SIGN_IN_TIMED_OUT }

internal fun classifyAuthErrorDiagnostic(
    authStatus: ProviderAuthStatus? = null,
    rawError: String? = null,
): AuthErrorDiagnostic? {
    if (authStatus?.isSignInTimedOut == true) return AuthErrorDiagnostic.SIGN_IN_TIMED_OUT
    if (authStatus?.isRevokedOrNonRetryable == true || authStatus?.phase == AuthPhase.EXPIRED) {
        return AuthErrorDiagnostic.REVOKED_OR_EXPIRED
    }
    val lower = (authStatus?.error ?: rawError)?.lowercase() ?: return null
    return when {
        "sign-in timed out" in lower || "signin timed out" in lower || "login timed out" in lower ->
            AuthErrorDiagnostic.SIGN_IN_TIMED_OUT
        "revoked" in lower || "time limit" in lower || "login expired" in lower ||
            "token expired" in lower || "auth_required" in lower || "invalid authentication" in lower ->
            AuthErrorDiagnostic.REVOKED_OR_EXPIRED
        else -> null
    }
}

@Composable
internal fun authErrorDiagnosticText(diagnostic: AuthErrorDiagnostic): String = when (diagnostic) {
    AuthErrorDiagnostic.REVOKED_OR_EXPIRED -> stringResource(R.string.agclio_auth_status_revoked_relogin)
    AuthErrorDiagnostic.SIGN_IN_TIMED_OUT -> stringResource(R.string.agclio_auth_status_signin_timeout)
}

@Composable
fun claudeStatusEntry(
    state: ClaudeStatus,
    status: ClaudeCliStatus?,
    error: String?,
    serverRestarting: Boolean,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    onRestartServer: (() -> Unit)?,
    onRetry: () -> Unit,
    authStatus: ProviderAuthStatus? = null,
): AgentStatusEntry {
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.CLAUDE, stringResource(R.string.main_ui_restarting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
    }
    val auth = status?.auth
    val label = stringResource(when (state) {
            ClaudeStatus.CHECKING -> R.string.bridge_ui_checking
            ClaudeStatus.BRIDGE_OFFLINE -> R.string.main_ui_bridge_offline
            ClaudeStatus.BRIDGE_OUTDATED -> R.string.main_ui_restart_needed
            ClaudeStatus.NOT_INSTALLED -> R.string.main_ui_claude_code_not_found
            ClaudeStatus.SIGNED_OUT -> R.string.main_ui_sign_in_required
            ClaudeStatus.SIGNING_IN -> R.string.claude_settings_screen_signing_in
            ClaudeStatus.READY -> R.string.main_ui_ready
            ClaudeStatus.ERROR -> R.string.markdown_content_error
        })
    val color = agentStatusColor(state)
    val settingsLabel = stringResource(R.string.agclio_codex_settings_open_settings)
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CLAUDE, label, color, detail, action,
        pending = state == ClaudeStatus.CHECKING || state == ClaudeStatus.SIGNING_IN,
        isReady = state == ClaudeStatus.READY,
        needsInstall = state == ClaudeStatus.NOT_INSTALLED,
        isSignedOut = state == ClaudeStatus.SIGNED_OUT,
        secondaryAction = when (state) {
            ClaudeStatus.BRIDGE_OFFLINE, ClaudeStatus.ERROR -> AgentStatusAction(settingsLabel, onSetup)
            else -> null
        }
    )
    return when (state) {
        ClaudeStatus.CHECKING -> entry(stringResource(R.string.main_ui_looking_for_the_claude_code_cli_and))
        ClaudeStatus.BRIDGE_OFFLINE -> entry(error ?: stringResource(R.string.main_ui_the_local_server_is_not_running), onRestartServer?.let { AgentStatusAction(stringResource(R.string.servers_settings_screen_start), it) })
        ClaudeStatus.BRIDGE_OUTDATED -> entry(error, onRestartServer?.let { AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), it) })
        ClaudeStatus.NOT_INSTALLED -> entry(stringResource(R.string.agclio_setup_install_detail, "Claude Code"), AgentStatusAction(stringResource(R.string.agclio_setup_open_install), onSetup))
        ClaudeStatus.SIGNED_OUT -> entry(stringResource(R.string.main_ui_sign_in_with_your_claude_subscription_or), AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn))
        ClaudeStatus.SIGNING_IN -> entry(stringResource(R.string.main_ui_finish_signing_in_in_your_browser), AgentStatusAction(stringResource(R.string.artifact_download_open), onSignIn))
        ClaudeStatus.READY -> entry(
            listOfNotNull(
                auth?.email ?: authStatus?.email?.takeIf { it.isNotBlank() },
                (auth?.subscriptionType ?: authStatus?.plan)?.let { claudePlanLabel(it) },
                status?.version?.substringBefore(" "),
            ).joinToString(" · ").ifBlank { null }
        )
        ClaudeStatus.ERROR -> {
            val diag = classifyAuthErrorDiagnostic(authStatus, error)
            val detail = diag?.let { authErrorDiagnosticText(it) } ?: error
            val primaryAction = if (diag != null) {
                AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn)
            } else {
                AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry)
            }
            entry(detail, primaryAction)
        }
    }
}

internal fun openCodeStatusLabelRes(state: OpenCodeState): Int = when (state) {
    OpenCodeState.CHECKING -> R.string.bridge_ui_checking
    OpenCodeState.READY -> R.string.main_ui_ready
    OpenCodeState.NOT_INSTALLED -> R.string.android_dev_screen_not_installed
    OpenCodeState.DISABLED -> R.string.main_ui_turned_off_on_the_server
    OpenCodeState.OUTDATED -> R.string.main_ui_server_update_needed
    OpenCodeState.INACTIVE -> R.string.main_ui_ready
    OpenCodeState.OFFLINE -> R.string.main_ui_server_offline
    OpenCodeState.ERROR -> R.string.markdown_content_error
}

@Composable
fun openCodeStatusEntry(
    state: ai.antigem.data.agent.opencode.OpenCodeState,
    status: ai.antigem.data.agent.opencode.OpenCodeStatus?,
    serverRestarting: Boolean,
    onSetup: () -> Unit,
    onRestartServer: (() -> Unit)?,
    onRetry: () -> Unit,
    onOpenSettings: (() -> Unit)? = null,
    authStatus: ProviderAuthStatus? = null,
): AgentStatusEntry {
    val color = agentStatusColor(state)
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.OPENCODE, stringResource(R.string.main_ui_restarting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
    }
    val label = stringResource(openCodeStatusLabelRes(state))
    fun entry(detail: String? = null, action: AgentStatusAction? = null, secondaryAction: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.OPENCODE, label, color, detail, action,
        pending = state == OpenCodeState.CHECKING,
        isReady = state == OpenCodeState.READY || state == OpenCodeState.INACTIVE,
        needsInstall = state == OpenCodeState.NOT_INSTALLED,
        secondaryAction = secondaryAction
    )
    val settingsAction = onOpenSettings?.let { AgentStatusAction(stringResource(R.string.agclio_codex_settings_open_settings), it) }
    return when (state) {
        OpenCodeState.CHECKING -> entry(stringResource(R.string.main_ui_starting_waiting_for_the_server))
        OpenCodeState.READY -> entry(listOfNotNull(status?.version?.let { "OpenCode $it" }, if (status?.running == true) stringResource(R.string.claude_chat_controls_running_2) else stringResource(R.string.main_ui_starts_with_the_first_message)).joinToString(" · "))
        OpenCodeState.NOT_INSTALLED -> entry(stringResource(R.string.agclio_setup_install_detail, "OpenCode"), AgentStatusAction(stringResource(R.string.agclio_setup_open_install), onSetup))
        OpenCodeState.DISABLED -> entry(stringResource(R.string.main_ui_the_server_was_started_with_opencode_off), onRestartServer?.let { AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), it) })
        OpenCodeState.OUTDATED -> entry(stringResource(R.string.main_ui_this_server_has_no_opencode_support_yet), onRestartServer?.let { AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), it) })
        OpenCodeState.INACTIVE -> entry(stringResource(R.string.main_ui_starts_with_the_first_message), secondaryAction = settingsAction)
        OpenCodeState.OFFLINE -> entry(stringResource(R.string.main_ui_the_server_is_not_running), onRestartServer?.let { AgentStatusAction(stringResource(R.string.servers_settings_screen_start), it) }, settingsAction)
        OpenCodeState.ERROR -> {
            val diag = classifyAuthErrorDiagnostic(authStatus, status?.error)
            val detail = diag?.let { authErrorDiagnosticText(it) } ?: status?.error
            entry(detail, AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry), settingsAction)
        }
    }
}

internal fun codexStatusLabelRes(state: CodexState): Int = when (state) {
    CodexState.CHECKING -> R.string.bridge_ui_checking
    CodexState.READY -> R.string.main_ui_ready
    CodexState.SIGNED_OUT -> R.string.main_ui_not_signed_in
    CodexState.NOT_INSTALLED -> R.string.android_dev_screen_not_installed
    CodexState.DISABLED -> R.string.main_ui_turned_off_on_the_server
    CodexState.OUTDATED -> R.string.main_ui_server_update_needed
    CodexState.INACTIVE -> R.string.main_ui_ready
    CodexState.OFFLINE -> R.string.main_ui_server_offline
    CodexState.ERROR -> R.string.markdown_content_error
}

@Composable
fun codexStatusEntry(
    state: ai.antigem.data.agent.codex.CodexState,
    status: ai.antigem.data.agent.codex.CodexStatus?,
    account: ai.antigem.data.agent.codex.CodexAccount?,
    serverRestarting: Boolean,
    onSetup: () -> Unit,
    onSignIn: () -> Unit,
    onRestartServer: (() -> Unit)?,
    onRetry: () -> Unit,
    onOpenSettings: (() -> Unit)? = null,
    authStatus: ProviderAuthStatus? = null,
): AgentStatusEntry {
    val color = agentStatusColor(state)
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.CODEX, stringResource(R.string.main_ui_restarting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
    }
    val label = stringResource(codexStatusLabelRes(state))
    fun entry(detail: String? = null, action: AgentStatusAction? = null, secondaryAction: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CODEX, label, color, detail, action,
        pending = state == CodexState.CHECKING,
        isReady = state == CodexState.READY || state == CodexState.INACTIVE,
        needsInstall = state == CodexState.NOT_INSTALLED,
        isSignedOut = state == CodexState.SIGNED_OUT,
        secondaryAction = secondaryAction
    )
    val settingsAction = onOpenSettings?.let { AgentStatusAction(stringResource(R.string.agclio_codex_settings_open_settings), it) }
    return when (state) {
        CodexState.CHECKING -> entry(stringResource(R.string.main_ui_starting_waiting_for_the_server))
        CodexState.READY -> entry(
            listOfNotNull(
                account?.email ?: authStatus?.email?.takeIf { it.isNotBlank() },
                (account?.plan ?: authStatus?.plan)?.replaceFirstChar { it.uppercase() },
                status?.version?.let { "Codex $it" },
            ).joinToString(" · ").ifBlank { null }
        )
        CodexState.SIGNED_OUT -> entry(stringResource(R.string.main_ui_sign_in_with_your_chatgpt_account_to), AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn))
        CodexState.NOT_INSTALLED -> entry(
            stringResource(R.string.agclio_setup_install_detail, "Codex"),
            AgentStatusAction(stringResource(R.string.agclio_setup_open_install), onSetup)
        )
        CodexState.DISABLED -> entry(stringResource(R.string.main_ui_the_server_was_started_with_codex_off), onRestartServer?.let { AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), it) })
        CodexState.OUTDATED -> entry(stringResource(R.string.main_ui_this_server_has_no_codex_support_yet), onRestartServer?.let { AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), it) })
        CodexState.INACTIVE -> entry(stringResource(R.string.main_ui_starts_with_the_first_message), secondaryAction = settingsAction)
        CodexState.OFFLINE -> entry(stringResource(R.string.main_ui_the_server_is_not_running), onRestartServer?.let { AgentStatusAction(stringResource(R.string.servers_settings_screen_start), it) }, settingsAction)
        CodexState.ERROR -> {
            val diag = classifyAuthErrorDiagnostic(authStatus, status?.error)
            val detail = diag?.let { authErrorDiagnosticText(it) } ?: status?.error
            val primaryAction = if (diag != null) {
                AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn)
            } else {
                AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry)
            }
            entry(detail, primaryAction, settingsAction)
        }
    }
}

fun claudePlanLabel(raw: String): String = when (raw.lowercase()) {
    "pro" -> "Pro"
    "max" -> "Max"
    "team" -> "Team"
    "enterprise" -> "Enterprise"
    else -> raw.replaceFirstChar { it.uppercase() }
}

@Composable
fun dshStatusEntry(
    runtimeStatus: DshLocalRuntime.Status,
    accountState: DshAccountManager.State,
    connected: Boolean,
    remote: Boolean,
    error: String?,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    authStatus: ProviderAuthStatus? = null,
): AgentStatusEntry {
    val settings = AgentStatusAction(stringResource(R.string.agclio_codex_settings_open_settings), onOpenSettings)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val phase = runtimeStatus.phase
    val rustSignedIn = authStatus?.phase == AuthPhase.SIGNED_IN
    val rustSignedOut = authStatus?.phase == AuthPhase.SIGNED_OUT || authStatus?.phase == AuthPhase.EXPIRED
    val rustSigningIn = authStatus?.phase == AuthPhase.SIGNING_IN
    val signedIn = rustSignedIn || (!rustSignedOut && accountState.signedIn)
    val signedOut = rustSignedOut || (!rustSignedIn && accountState.phase == DshAccountManager.Phase.SIGNED_OUT)
    val failure = if (connected) accountState.error else error ?: runtimeStatus.error.takeUnless { remote }
    return when {
        !remote && phase == DshLocalRuntime.Phase.INSTALLING -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.agclio_settings_dsh_installing), muted,
            pending = true, secondaryAction = settings
        )
        !remote && phase == DshLocalRuntime.Phase.STARTING -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.agclio_settings_dsh_starting), muted,
            pending = true, secondaryAction = settings
        )
        connected && (signedIn || accountState.phase == DshAccountManager.Phase.UNSUPPORTED) -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.main_ui_ready), AppColors.success,
            detail = accountState.profile?.displayName ?: authStatus?.email?.takeIf { it.isNotBlank() }, isReady = true
        )
        remote && (!connected || signedOut) -> AgentStatusEntry(
            AgentKind.DSH, stringResource(if (connected) R.string.main_ui_not_signed_in else R.string.agclio_settings_not_connected),
            AppColors.warning, detail = stringResource(R.string.agclio_setup_remote_dsh),
            action = if (connected) settings else AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry),
            secondaryAction = if (connected) null else settings,
            isSignedOut = connected && signedOut
        )
        accountState.signingIn || rustSigningIn -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.agent_secondary_dsh_waiting), muted,
            detail = stringResource(R.string.main_ui_finish_signing_in_in_your_browser), pending = true
        )
        signedOut && (connected || runtimeStatus.installed) -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.main_ui_not_signed_in), AppColors.warning,
            detail = stringResource(R.string.agclio_setup_dsh_login),
            action = AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn),
            isSignedOut = true
        )
        !remote && !connected && !runtimeStatus.installed -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.android_dev_screen_not_installed), AppColors.warning,
            detail = stringResource(R.string.agclio_setup_install_detail, "DeepSeek"),
            action = AgentStatusAction(stringResource(R.string.agclio_setup_open_install), onSetup),
            needsInstall = true
        )
        !failure.isNullOrBlank() || (!connected && phase == DshLocalRuntime.Phase.ERROR) -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.agclio_setup_check_failed), AppColors.danger,
            detail = failure, action = AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry),
            secondaryAction = settings
        )
        connected -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.bridge_ui_checking), muted,
            pending = true, secondaryAction = settings
        )
        signedIn || accountState.phase == DshAccountManager.Phase.UNSUPPORTED -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.main_ui_ready), AppColors.success,
            detail = stringResource(R.string.chat_cli_wakes_on_send),
            isReady = true, secondaryAction = settings,
        )
        else -> AgentStatusEntry(
            AgentKind.DSH, stringResource(R.string.agent_management_state_unknown), muted,
            detail = stringResource(R.string.chat_cli_wakes_on_send),
            secondaryAction = settings,
        )
    }
}
