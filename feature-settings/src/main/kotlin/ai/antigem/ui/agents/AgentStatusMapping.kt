package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeCliStatus
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.agent.opencode.OpenCodeState
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.data.remote.SystemStatus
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
    OpenCodeState.INACTIVE, OpenCodeState.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    OpenCodeState.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
    OpenCodeState.DISABLED, OpenCodeState.OUTDATED, OpenCodeState.NOT_INSTALLED -> AppColors.warning
    OpenCodeState.READY -> AppColors.success
    OpenCodeState.ERROR -> AppColors.danger
}

@Composable
internal fun agentStatusColor(status: CodexState): Color = when (status) {
    CodexState.INACTIVE, CodexState.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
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
    onRestartServer: () -> Unit,
    notInstalled: Boolean = false,
    onInstall: () -> Unit = {},
    onOpenSettings: (() -> Unit)? = null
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
        isReady = status == SystemStatus.READY && !pending && !notInstalled,
        secondaryAction = secondaryAction
    )
    val settingsAction = onOpenSettings?.let { AgentStatusAction("前往配置", it) }
    return when {
        serverRestarting -> entry(stringResource(R.string.main_ui_restarting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
        isAuthBusy -> entry(stringResource(R.string.claude_settings_screen_signing_in), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_finish_signing_in_with_google_in_your), AgentStatusAction(stringResource(R.string.android_dev_screen_check), onCheckAuth), pending = true)
        status == SystemStatus.OFFLINE && inStartupGrace -> entry(stringResource(R.string.main_ui_starting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_starting_the_local_server), pending = true)
        notInstalled -> entry(stringResource(R.string.upgrade_201_agy_not_installed), color = AppColors.warning, detail = stringResource(R.string.upgrade_201_agy_install_detail), action = AgentStatusAction(stringResource(R.string.claude_settings_screen_install), onInstall))
        status == SystemStatus.OFFLINE && state is SystemConnectionState.Connected -> entry(
            stringResource(R.string.settings_offline),
            detail = stringResource(R.string.main_ui_the_antigravity_hub_is_stopped),
            action = AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer),
            secondaryAction = settingsAction
        )
        status == SystemStatus.OFFLINE -> entry(
            stringResource(R.string.settings_offline),
            detail = stringResource(R.string.main_ui_the_local_server_is_not_running),
            action = AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer),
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
            action = if (state is SystemConnectionState.Connected) AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer) else AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry),
            secondaryAction = settingsAction
        )
    }
}

/** True when the hub reports that its agy CLI is missing. */
fun agyNotInstalled(state: SystemConnectionState, cli: ai.antigem.data.remote.BridgeInfo.AgyCli?): Boolean =
    state.status == SystemStatus.ERROR &&
        ((state as? SystemConnectionState.Connected)?.error?.startsWith("agy is not installed") == true || cli?.installed == false)

@Composable
fun claudeStatusEntry(
    state: ClaudeStatus,
    status: ClaudeCliStatus?,
    error: String?,
    serverRestarting: Boolean,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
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
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CLAUDE, label, color, detail, action,
        pending = state == ClaudeStatus.CHECKING || state == ClaudeStatus.SIGNING_IN,
        isReady = state == ClaudeStatus.READY,
        isSignedOut = state == ClaudeStatus.SIGNED_OUT,
        secondaryAction = when (state) {
            ClaudeStatus.BRIDGE_OFFLINE, ClaudeStatus.ERROR -> AgentStatusAction("前往配置", onSetup)
            else -> null
        }
    )
    return when (state) {
        ClaudeStatus.CHECKING -> entry(stringResource(R.string.main_ui_looking_for_the_claude_code_cli_and))
        ClaudeStatus.BRIDGE_OFFLINE -> entry(error ?: stringResource(R.string.main_ui_the_local_server_is_not_running), AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer))
        ClaudeStatus.BRIDGE_OUTDATED -> entry(error, AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer))
        ClaudeStatus.NOT_INSTALLED -> entry(stringResource(R.string.main_ui_the_claude_cli_is_not_installed_on), AgentStatusAction(stringResource(R.string.claude_settings_screen_install), onSetup))
        ClaudeStatus.SIGNED_OUT -> entry(stringResource(R.string.main_ui_sign_in_with_your_claude_subscription_or), AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn))
        ClaudeStatus.SIGNING_IN -> entry(stringResource(R.string.main_ui_finish_signing_in_in_your_browser), AgentStatusAction(stringResource(R.string.artifact_download_open), onSignIn))
        ClaudeStatus.READY -> entry(
            listOfNotNull(auth?.email, auth?.subscriptionType?.let { claudePlanLabel(it) }, status?.version?.substringBefore(" "))
                .joinToString(" · ").ifBlank { null }
        )
        ClaudeStatus.ERROR -> entry(error, AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry))
    }
}

internal fun openCodeStatusLabelRes(state: OpenCodeState): Int = when (state) {
    OpenCodeState.CHECKING -> R.string.bridge_ui_checking
    OpenCodeState.READY -> R.string.main_ui_ready
    OpenCodeState.NOT_INSTALLED -> R.string.android_dev_screen_not_installed
    OpenCodeState.DISABLED -> R.string.main_ui_turned_off_on_the_server
    OpenCodeState.OUTDATED -> R.string.main_ui_server_update_needed
    OpenCodeState.INACTIVE -> R.string.main_ui_not_running
    OpenCodeState.OFFLINE -> R.string.main_ui_server_offline
    OpenCodeState.ERROR -> R.string.markdown_content_error
}

@Composable
fun openCodeStatusEntry(
    state: ai.antigem.data.agent.opencode.OpenCodeState,
    status: ai.antigem.data.agent.opencode.OpenCodeStatus?,
    serverRestarting: Boolean,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: (() -> Unit)? = null
): AgentStatusEntry {
    val color = agentStatusColor(state)
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.OPENCODE, stringResource(R.string.main_ui_restarting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
    }
    val label = stringResource(openCodeStatusLabelRes(state))
    fun entry(detail: String? = null, action: AgentStatusAction? = null, secondaryAction: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.OPENCODE, label, color, detail, action,
        pending = state == OpenCodeState.CHECKING,
        isReady = state == OpenCodeState.READY,
        secondaryAction = secondaryAction
    )
    val settingsAction = onOpenSettings?.let { AgentStatusAction(stringResource(R.string.agclio_codex_settings_open_settings), it) }
    return when (state) {
        OpenCodeState.CHECKING -> entry(stringResource(R.string.main_ui_starting_waiting_for_the_server))
        OpenCodeState.READY -> entry(listOfNotNull(status?.version?.let { "OpenCode $it" }, if (status?.running == true) stringResource(R.string.claude_chat_controls_running_2) else stringResource(R.string.main_ui_starts_with_the_first_message)).joinToString(" · "))
        OpenCodeState.NOT_INSTALLED -> entry(stringResource(R.string.main_ui_opencode_is_not_installed_yet_the_app), AgentStatusAction(stringResource(R.string.claude_settings_screen_install), onSetup))
        OpenCodeState.DISABLED -> entry(stringResource(R.string.main_ui_the_server_was_started_with_opencode_off), AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer))
        OpenCodeState.OUTDATED -> entry(stringResource(R.string.main_ui_this_server_has_no_opencode_support_yet), AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer))
        OpenCodeState.INACTIVE -> entry(stringResource(R.string.main_ui_starts_with_the_first_message), AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer), settingsAction)
        OpenCodeState.OFFLINE -> entry(stringResource(R.string.main_ui_the_server_is_not_running), AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer), settingsAction)
        OpenCodeState.ERROR -> entry(status?.error, AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry), settingsAction)
    }
}

internal fun codexStatusLabelRes(state: CodexState): Int = when (state) {
    CodexState.CHECKING -> R.string.bridge_ui_checking
    CodexState.READY -> R.string.main_ui_ready
    CodexState.SIGNED_OUT -> R.string.main_ui_not_signed_in
    CodexState.NOT_INSTALLED -> R.string.android_dev_screen_not_installed
    CodexState.DISABLED -> R.string.main_ui_turned_off_on_the_server
    CodexState.OUTDATED -> R.string.main_ui_server_update_needed
    CodexState.INACTIVE -> R.string.main_ui_not_running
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
    onRestartServer: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: (() -> Unit)? = null
): AgentStatusEntry {
    val color = agentStatusColor(state)
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.CODEX, stringResource(R.string.main_ui_restarting), MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
    }
    val label = stringResource(codexStatusLabelRes(state))
    fun entry(detail: String? = null, action: AgentStatusAction? = null, secondaryAction: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CODEX, label, color, detail, action,
        pending = state == CodexState.CHECKING,
        isReady = state == CodexState.READY,
        isSignedOut = state == CodexState.SIGNED_OUT,
        secondaryAction = secondaryAction
    )
    val settingsAction = onOpenSettings?.let { AgentStatusAction(stringResource(R.string.agclio_codex_settings_open_settings), it) }
    return when (state) {
        CodexState.CHECKING -> entry(stringResource(R.string.main_ui_starting_waiting_for_the_server))
        CodexState.READY -> entry(
            listOfNotNull(account?.email, account?.plan?.replaceFirstChar { it.uppercase() }, status?.version?.let { "Codex $it" })
                .joinToString(" · ").ifBlank { null }
        )
        CodexState.SIGNED_OUT -> entry(stringResource(R.string.main_ui_sign_in_with_your_chatgpt_account_to), AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn))
        CodexState.NOT_INSTALLED -> entry(
            if (status?.termux_package == true) stringResource(R.string.main_ui_codex_is_not_installed_yet_pkg_install)
            else stringResource(R.string.main_ui_codex_is_not_installed_yet_the_app),
            AgentStatusAction(stringResource(R.string.claude_settings_screen_install), onSetup)
        )
        CodexState.DISABLED -> entry(stringResource(R.string.main_ui_the_server_was_started_with_codex_off), AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer))
        CodexState.OUTDATED -> entry(stringResource(R.string.main_ui_this_server_has_no_codex_support_yet), AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer))
        CodexState.INACTIVE -> entry(stringResource(R.string.main_ui_starts_with_the_first_message), AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer), settingsAction)
        CodexState.OFFLINE -> entry(stringResource(R.string.main_ui_the_server_is_not_running), AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer), settingsAction)
        CodexState.ERROR -> entry(status?.error, AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry), settingsAction)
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
    runtimeStatus: ai.antigem.data.local.DshLocalRuntime.Status,
    accountState: ai.antigem.data.agent.dsh.DshAccountManager.State,
    connected: Boolean,
    error: String?,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    onStart: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: (() -> Unit)? = null
): AgentStatusEntry {
    val settingsAction = onOpenSettings?.let { AgentStatusAction("前往配置", it) }
    return when {
        runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.INSTALLING -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "正在安装 dsh",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            detail = "正在安装 ${ai.antigem.data.local.DshLocalRuntime.NPM_PACKAGE}…",
            pending = true,
            secondaryAction = settingsAction
        )
        runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.STARTING -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "正在启动",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            detail = "正在启动本地 DeepSeek Harness 引擎…",
            pending = true,
            secondaryAction = settingsAction
        )
        accountState.signingIn -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "登录中",
            color = AppColors.warning,
            detail = "请在浏览器中完成 DeepSeek 官方账号授权",
            action = AgentStatusAction("打开登录页", onSignIn),
            pending = true
        )
        connected && accountState.signedIn -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = stringResource(R.string.main_ui_ready),
            color = AppColors.success,
            detail = listOfNotNull(
                accountState.profile?.displayName,
                runtimeStatus.port?.let { "127.0.0.1:$it" }
            ).joinToString(" · ").ifBlank { "DeepSeek Harness 已连接" },
            isReady = true
        )
        connected && accountState.phase == ai.antigem.data.agent.dsh.DshAccountManager.Phase.SIGNED_OUT -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = stringResource(R.string.main_ui_not_signed_in),
            color = AppColors.warning,
            detail = "使用 DeepSeek 官方账号登录（支持微信 / 手机号 / 密码，无需 API Key）",
            action = AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn),
            isSignedOut = true,
            secondaryAction = settingsAction
        )
        connected && accountState.phase == ai.antigem.data.agent.dsh.DshAccountManager.Phase.UNSUPPORTED -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = stringResource(R.string.main_ui_ready),
            color = AppColors.success,
            detail = runtimeStatus.baseUrl ?: "DeepSeek Harness 已连接（API Key 模式）",
            isReady = true
        )
        connected -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "检查登录状态",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            detail = "已连接本地 DSH 引擎，正在同步 DeepSeek 账号状态…",
            action = AgentStatusAction(stringResource(R.string.claude_settings_screen_sign_in), onSignIn),
            pending = true,
            secondaryAction = settingsAction
        )
        !runtimeStatus.installed -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = stringResource(R.string.android_dev_screen_not_installed),
            color = AppColors.warning,
            detail = "尚未安装 @deepseek-ai/dsh，点击前往安装并登录 DeepSeek 官方账号",
            action = AgentStatusAction(stringResource(R.string.claude_settings_screen_install), onSetup)
        )
        runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.ERROR || !error.isNullOrBlank() -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = stringResource(R.string.markdown_content_error),
            color = AppColors.danger,
            detail = error ?: runtimeStatus.error ?: "DSH 引擎连接失败",
            action = AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry),
            secondaryAction = settingsAction
        )
        else -> AgentStatusEntry(
            agent = AgentKind.DSH,
            label = stringResource(R.string.main_ui_server_offline),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            detail = "本地 DSH 引擎未启动，启动后即可使用 DeepSeek Harness",
            action = AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onStart),
            secondaryAction = settingsAction
        )
    }
}
