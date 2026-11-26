package ai.antigem.ui.agents

import ai.antigem.theme.AppColors
import ai.antigem.theme.AntiGemDesign
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.claude.ClaudeCliStatus
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.opencode.OpenCodeState
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.SystemConnectionState
import ai.antigem.data.remote.SystemStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.label

/** One agent's health: drives the split status dot, its popup, the accounts dialog and the empty chat. */
data class AgentStatusEntry(
    val agent: AgentKind,
    val label: String,
    val color: Color,
    val detail: String? = null,
    val action: AgentStatusAction? = null,
    /** Transitional (starting, checking, signing in): the dot pulses. */
    val pending: Boolean = false,
    val isReady: Boolean = false,
    val isSignedOut: Boolean = false,
    val secondaryAction: AgentStatusAction? = null
)

class AgentStatusAction(val label: String, val onClick: () -> Unit)

@Composable
private fun statusColor(status: SystemStatus): Color = when (status) {
    SystemStatus.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    SystemStatus.STARTING, SystemStatus.ACQUIRING_CSRF, SystemStatus.CHECKING_AUTH -> AppColors.info
    SystemStatus.UNAUTHENTICATED -> AppColors.warning
    SystemStatus.READY -> AppColors.success
    SystemStatus.ERROR -> AppColors.danger
}

@Composable
internal fun agentStatusColor(status: ClaudeStatus): Color = when (status) {
    ClaudeStatus.BRIDGE_OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    ClaudeStatus.CHECKING, ClaudeStatus.SIGNING_IN -> AppColors.info
    ClaudeStatus.BRIDGE_OUTDATED, ClaudeStatus.NOT_INSTALLED, ClaudeStatus.SIGNED_OUT -> AppColors.warning
    ClaudeStatus.READY -> AppColors.success
    ClaudeStatus.ERROR -> AppColors.danger
}

@Composable
internal fun agentStatusColor(status: OpenCodeState): Color = when (status) {
    OpenCodeState.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    OpenCodeState.CHECKING -> AppColors.info
    OpenCodeState.DISABLED, OpenCodeState.OUTDATED, OpenCodeState.NOT_INSTALLED -> AppColors.warning
    OpenCodeState.READY -> AppColors.success
    OpenCodeState.ERROR -> AppColors.danger
}

@Composable
internal fun agentStatusColor(status: CodexState): Color = when (status) {
    CodexState.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
    CodexState.CHECKING -> AppColors.info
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
    onInstall: () -> Unit = {}
): AgentStatusEntry {
    val status = state.status
    val defaultColor = statusColor(status)
    fun entry(label: String, color: Color = defaultColor, detail: String? = null, action: AgentStatusAction? = null, pending: Boolean = false) =
        AgentStatusEntry(AgentKind.AGY, label, color, detail, action, pending, isReady = status == SystemStatus.READY && !pending && !notInstalled)
    return when {
        serverRestarting -> entry(stringResource(R.string.main_ui_restarting), AppColors.info, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
        isAuthBusy -> entry(stringResource(R.string.claude_settings_screen_signing_in), AppColors.info, stringResource(R.string.main_ui_finish_signing_in_with_google_in_your), AgentStatusAction(stringResource(R.string.android_dev_screen_check), onCheckAuth), pending = true)
        status == SystemStatus.OFFLINE && inStartupGrace -> entry(stringResource(R.string.main_ui_starting), AppColors.info, stringResource(R.string.main_ui_starting_the_local_server), pending = true)
        notInstalled -> entry(stringResource(R.string.upgrade_201_agy_not_installed), color = AppColors.warning, detail = stringResource(R.string.upgrade_201_agy_install_detail), action = AgentStatusAction(stringResource(R.string.claude_settings_screen_install), onInstall))
        status == SystemStatus.OFFLINE && state is SystemConnectionState.Connected -> entry(
            stringResource(R.string.settings_offline),
            detail = stringResource(R.string.main_ui_the_antigravity_hub_is_stopped),
            action = AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer)
        )
        status == SystemStatus.OFFLINE -> entry(
            stringResource(R.string.settings_offline),
            detail = stringResource(R.string.main_ui_the_local_server_is_not_running),
            action = AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer)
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
            action = if (state is SystemConnectionState.Connected) AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer) else AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry)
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
        return AgentStatusEntry(AgentKind.CLAUDE, stringResource(R.string.main_ui_restarting), AppColors.info, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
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
    val retryAction = AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry)
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CLAUDE, label, color, detail, action,
        pending = state == ClaudeStatus.CHECKING || state == ClaudeStatus.SIGNING_IN,
        isReady = state == ClaudeStatus.READY,
        isSignedOut = state == ClaudeStatus.SIGNED_OUT,
        secondaryAction = retryAction.takeIf {
            state == ClaudeStatus.NOT_INSTALLED || state == ClaudeStatus.BRIDGE_OUTDATED || state == ClaudeStatus.BRIDGE_OFFLINE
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

@Composable
fun openCodeStatusEntry(
    state: ai.antigem.data.agent.opencode.OpenCodeState,
    status: ai.antigem.data.agent.opencode.OpenCodeStatus?,
    serverRestarting: Boolean,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
): AgentStatusEntry {
    val color = agentStatusColor(state)
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.OPENCODE, stringResource(R.string.main_ui_restarting), AppColors.info, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
    }
    val label = stringResource(when (state) {
            OpenCodeState.CHECKING -> R.string.bridge_ui_checking
            OpenCodeState.READY -> R.string.main_ui_ready
            OpenCodeState.NOT_INSTALLED -> R.string.android_dev_screen_not_installed
            OpenCodeState.DISABLED -> R.string.main_ui_turned_off_on_the_server
            OpenCodeState.OUTDATED -> R.string.main_ui_server_update_needed
            OpenCodeState.OFFLINE -> R.string.main_ui_server_offline
            OpenCodeState.ERROR -> R.string.markdown_content_error
        })
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.OPENCODE, label, color, detail, action,
        pending = state == OpenCodeState.CHECKING,
        isReady = state == OpenCodeState.READY
    )
    return when (state) {
        OpenCodeState.CHECKING -> entry(stringResource(R.string.main_ui_starting_waiting_for_the_server))
        OpenCodeState.READY -> entry(listOfNotNull(status?.version?.let { "OpenCode $it" }, if (status?.running == true) stringResource(R.string.claude_chat_controls_running_2) else stringResource(R.string.main_ui_starts_with_the_first_message)).joinToString(" · "))
        OpenCodeState.NOT_INSTALLED -> entry(stringResource(R.string.main_ui_opencode_is_not_installed_yet_the_app), AgentStatusAction(stringResource(R.string.claude_settings_screen_install), onSetup))
        OpenCodeState.DISABLED -> entry(stringResource(R.string.main_ui_the_server_was_started_with_opencode_off), AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer))
        OpenCodeState.OUTDATED -> entry(stringResource(R.string.main_ui_this_server_has_no_opencode_support_yet), AgentStatusAction(stringResource(R.string.codex_settings_screen_restart), onRestartServer))
        OpenCodeState.OFFLINE -> entry(stringResource(R.string.main_ui_the_server_is_not_running), AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer))
        OpenCodeState.ERROR -> entry(status?.error, AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry))
    }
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
    onRetry: () -> Unit
): AgentStatusEntry {
    val color = agentStatusColor(state)
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.CODEX, stringResource(R.string.main_ui_restarting), AppColors.info, stringResource(R.string.main_ui_the_local_server_is_restarting), pending = true)
    }
    val label = stringResource(when (state) {
            CodexState.CHECKING -> R.string.bridge_ui_checking
            CodexState.READY -> R.string.main_ui_ready
            CodexState.SIGNED_OUT -> R.string.main_ui_not_signed_in
            CodexState.NOT_INSTALLED -> R.string.android_dev_screen_not_installed
            CodexState.DISABLED -> R.string.main_ui_turned_off_on_the_server
            CodexState.OUTDATED -> R.string.main_ui_server_update_needed
            CodexState.OFFLINE -> R.string.main_ui_server_offline
            CodexState.ERROR -> R.string.markdown_content_error
        })
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CODEX, label, color, detail, action,
        pending = state == CodexState.CHECKING,
        isReady = state == CodexState.READY,
        isSignedOut = state == CodexState.SIGNED_OUT
    )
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
        CodexState.OFFLINE -> entry(stringResource(R.string.main_ui_the_server_is_not_running), AgentStatusAction(stringResource(R.string.servers_settings_screen_start), onRestartServer))
        CodexState.ERROR -> entry(status?.error, AgentStatusAction(stringResource(R.string.chat_screen_retry), onRetry))
    }
}

fun claudePlanLabel(raw: String): String = when (raw.lowercase()) {
    "pro" -> "Pro"
    "max" -> "Max"
    "team" -> "Team"
    "enterprise" -> "Enterprise"
    else -> raw.replaceFirstChar { it.uppercase() }
}

/**
 * Connection dot for one or two agents. With two different states the upper half is [top] (Antigravity) and the
 * lower half [bottom] (Claude Code); the same state (or one agent) draws one solid dot.
 */
@Composable
fun AgentStatusDot(top: Color, bottom: Color?, modifier: Modifier = Modifier, size: Dp = 11.dp, pulsing: Boolean = false) =
    AgentStatusDot(listOfNotNull(top, bottom), modifier, size, pulsing)

/**
 * Connection dot for up to three agents, one slice each in the order given (Antigravity, Claude Code, OpenCode):
 * one agent is a solid dot, two are an upper and a lower half, three are thirds (top, lower right, lower left).
 * Agents in the same state draw one solid dot.
 */
@Composable
fun AgentStatusDot(colors: List<Color>, modifier: Modifier = Modifier, size: Dp = 11.dp, pulsing: Boolean = false) {
    val alpha = if (pulsing && !ai.antigem.theme.LocalReducedMotion.current) {
        val transition = rememberInfiniteTransition(label = "agent_dot")
        transition.animateFloat(1f, 0.4f, infiniteRepeatable(tween(850), RepeatMode.Reverse), label = "agent_dot_alpha").value
    } else 1f
    val slices = colors.ifEmpty { listOf(MaterialTheme.colorScheme.onSurfaceVariant) }
    Canvas(modifier.size(size).graphicsLayer { this.alpha = alpha }) {
        when {
            slices.distinct().size == 1 -> drawCircle(slices.first())
            slices.size == 2 -> {
                drawArc(slices[0], startAngle = 180f, sweepAngle = 180f, useCenter = true)
                drawArc(slices[1], startAngle = 0f, sweepAngle = 180f, useCenter = true)
            }
            else -> {
                // the first slice is centred on top (-90°), then clockwise
                val sweep = 360f / slices.size
                slices.forEachIndexed { i, c -> drawArc(c, startAngle = -90f - sweep / 2 + i * sweep, sweepAngle = sweep, useCenter = true) }
            }
        }
    }
}

/** Round agent mark rendering the authentic brand SVG logo with an optional independent status badge. */
@Composable
fun AgentMark(agent: AgentKind, modifier: Modifier = Modifier, size: Dp = 32.dp, statusColor: Color? = null) {
    Box(modifier.size(size)) {
        Box(
            Modifier
                .size(size)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center
        ) {
            ai.antigem.ui.components.AgentBrandLogo(
                agent = agent,
                size = size * 0.56f,
                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor,
                contentDescription = agent.label()
            )
        }
        if (statusColor != null) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(size * 0.34f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(1.5.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
        }
    }
}

/** One agent row: mark, name, state, detail and its action. */
@Composable
fun AgentStatusRow(entry: AgentStatusEntry, modifier: Modifier = Modifier, onActionDone: () -> Unit = {}) {
    val statusTextColor = if (entry.isReady || entry.pending) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        entry.color
    }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AgentMark(entry.agent, size = 34.dp, statusColor = if (entry.isReady) null else statusTextColor)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(entry.agent.label(), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(6.dp))
                Text(entry.label, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = statusTextColor, maxLines = 1)
            }
            entry.detail?.let {
                Text(
                    it,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        entry.action?.let { action ->
            Spacer(Modifier.width(8.dp))
            AgentActionPill(action.label, MaterialTheme.colorScheme.onSurface) {
                action.onClick()
                onActionDone()
            }
        }
    }
}

@Composable
fun AgentActionPill(text: String, color: Color, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    ) {
        Text(
            text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        )
    }
}

/**
 * Top-bar status: the (split) dot; tapping opens each agent's state with its fix (sign in, set up, restart)
 * and the server logs.
 */
@Composable
fun AgentStatusIndicator(
    entries: List<AgentStatusEntry>,
    onOpenServerLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    var open by remember { mutableStateOf(false) }
    val agy = entries.find { it.agent == AgentKind.AGY }
    val claude = entries.find { it.agent == AgentKind.CLAUDE }
    val openCode = entries.find { it.agent == AgentKind.OPENCODE }
    val codex = entries.find { it.agent == AgentKind.CODEX }
    val neutralColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    // Normal/ready states stay monochrome; semantic colors appear only for offline/attention states.
    val colors = listOfNotNull(agy, claude, openCode, codex).map { entry ->
        if (entry.isReady || entry.pending) neutralColor else entry.color
    }
    Box(
        modifier = modifier.size(36.dp).clip(CircleShape).clickable { open = true },
        contentAlignment = Alignment.Center
    ) {
        AgentStatusDot(
            colors = colors,
            size = if (colors.distinct().size > 1) 12.dp else 11.dp,
            pulsing = entries.any { it.pending }
        )
        AgentStatusMenu(entries, expanded = open, onDismiss = { open = false }, onOpenServerLogs = onOpenServerLogs)
    }
}

/**
 * The agents' status popup (each agent's state with its fix, the server logs and, with [onRestartServer], a restart
 * of the server, which many did not find inside the logs); anchored to its parent.
 */
@Composable
fun AgentStatusMenu(
    entries: List<AgentStatusEntry>,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpenServerLogs: () -> Unit,
    onRestartServer: (() -> Unit)? = null
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(16.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f)),
        shadowElevation = 8.dp,
        modifier = Modifier.width(300.dp)
    ) {
        Text(
            "智能体",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 8.dp)
        )
        Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            entries.forEach { AgentStatusRow(it) { onDismiss() } }
        }
        HorizontalDivider(
            Modifier.padding(top = 12.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        )
        Row(
            Modifier
                .fillMaxWidth()
                .clickable {
                    onDismiss()
                    onOpenServerLogs()
                }
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Outlined.Terminal, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.agent_status_ui_server_logs), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.size(18.dp))
        }
        if (onRestartServer != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        onDismiss()
                        onRestartServer()
                    }
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.RestartAlt, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.agent_status_ui_restart_server), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** Shared engine status and actions for an empty conversation. */
@Composable
fun AgentSetupPrompt(
    entry: AgentStatusEntry,
    onServerLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
    ) {
        AgentMark(entry.agent, size = 48.dp)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AgentStatusDot(listOf(entry.color), pulsing = entry.pending, size = 8.dp)
            Text(entry.label, style = MaterialTheme.typography.titleMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        entry.detail?.takeIf { it.isNotBlank() }?.let {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
        }
        entry.action?.let { action ->
            androidx.compose.material3.Button(onClick = action.onClick) { Text(action.label) }
        }
        entry.secondaryAction?.let { action ->
            androidx.compose.material3.TextButton(onClick = action.onClick) { Text(action.label) }
        }
        androidx.compose.material3.TextButton(onClick = onServerLogs) {
            Text(stringResource(R.string.agent_status_ui_server_logs))
        }
    }
}
