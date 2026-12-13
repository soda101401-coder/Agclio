package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** One-line notice above the input of a Claude chat that has messages but Claude Code is not ready. */
@Composable
fun ClaudeStatusBanner(
    state: ClaudeStatus,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (text, action) = when (state) {
        ClaudeStatus.SIGNED_OUT -> "Claude Code 未登录" to ("登录" to onSignIn)
        ClaudeStatus.SIGNING_IN -> "正在完成 Claude 登录…" to ("打开" to onSignIn)
        ClaudeStatus.NOT_INSTALLED -> "这台设备上没有 Claude Code" to ("安装" to onSetup)
        ClaudeStatus.BRIDGE_OUTDATED -> "重启本地服务以使用 Claude Code" to ("重启" to onRestartServer)
        ClaudeStatus.BRIDGE_OFFLINE -> "本地服务已离线，暂无法连接 Claude Code" to ("重试" to onRetry)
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

/** Frameless in-place status above the input while a sent message waits for Claude to boot. */
@Composable
fun ClaudeStartupNotice(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = AgclioDesign.spacing.lg,
                vertical = AgclioDesign.spacing.xs
            ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
    ) {
        DsLoadingRow(label = text)
        Text(
            text = stringResource(R.string.claude_status_views_the_first_message_of_a_chat_starts),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
