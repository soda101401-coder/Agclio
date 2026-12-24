package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** One-line notice above the input of a Claude chat that has messages but Claude Code is not ready. */
@Composable
fun ClaudeStatusBanner(
    state: ClaudeStatus,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    autoWake: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (text, action) = when (state) {
        ClaudeStatus.SIGNED_OUT -> stringResource(R.string.agclio_chat_shell_claude_signed_out) to (stringResource(R.string.agclio_chat_shell_sign_in) to onSignIn)
        ClaudeStatus.SIGNING_IN -> stringResource(R.string.agclio_chat_shell_claude_signing_in) to (stringResource(R.string.agclio_chat_shell_open) to onSignIn)
        ClaudeStatus.NOT_INSTALLED -> stringResource(R.string.agclio_chat_shell_claude_not_installed) to (stringResource(R.string.agclio_chat_shell_install) to onSetup)
        ClaudeStatus.BRIDGE_OUTDATED -> stringResource(R.string.agclio_chat_shell_claude_restart_required) to
            (stringResource(R.string.agclio_codex_settings_open_settings) to onSetup)
        ClaudeStatus.BRIDGE_OFFLINE -> if (autoWake) return else
            stringResource(R.string.agclio_chat_shell_claude_bridge_offline) to (stringResource(R.string.agclio_chat_shell_retry) to onRetry)
        else -> return
    }
    val tone = when (state) {
        ClaudeStatus.BRIDGE_OFFLINE -> DsStatusTone.DANGER
        ClaudeStatus.SIGNED_OUT, ClaudeStatus.NOT_INSTALLED, ClaudeStatus.BRIDGE_OUTDATED -> DsStatusTone.WARNING
        else -> DsStatusTone.NEUTRAL
    }
    DsHintBanner(
        text = text,
        tone = tone,
        actionLabel = action.first,
        onAction = action.second,
        modifier = modifier.padding(
            horizontal = AgclioDesign.spacing.md,
            vertical = AgclioDesign.spacing.xs
        )
    )
}
