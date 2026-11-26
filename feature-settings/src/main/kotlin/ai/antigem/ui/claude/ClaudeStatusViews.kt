package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.agents.AgentActionPill
import ai.antigem.ui.agents.AgentSetupPrompt
import ai.antigem.ui.agents.AgentStatusDot
import ai.antigem.ui.components.ClaudeAccent

/** Empty Claude chat when Claude Code is not ready: what is wrong and the one action that fixes it. */
@Composable
fun ClaudeStatusPrompt(
    state: ClaudeStatus,
    error: String?,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit,
    onServerLogs: () -> Unit,
    modifier: Modifier = Modifier,
    /** The local server is (re)starting: wait instead of reporting it offline. */
    serverStarting: Boolean = false
) {
    val dot = state.dotColor
    if (serverStarting) {
        AgentSetupPrompt(
            AgentKind.CLAUDE, "正在启动本地服务…", "Claude Code 马上就好。", modifier, ClaudeStatus.CHECKING.dotColor
        )
        return
    }
    when (state) {
        ClaudeStatus.CHECKING -> AgentSetupPrompt(
            AgentKind.CLAUDE, "正在检查 Claude Code…", "正在查找 Claude Code 命令行和你的登录状态。", modifier, dot
        )
        ClaudeStatus.SIGNED_OUT -> AgentSetupPrompt(
            AgentKind.CLAUDE,
            "登录 Claude Code",
            "使用 Claude Pro、Max 订阅或 Anthropic Console 账号，即可与 Claude Code 对话。",
            modifier, dot,
            actionLabel = "登录", onAction = onSignIn
        )
        ClaudeStatus.SIGNING_IN -> AgentSetupPrompt(
            AgentKind.CLAUDE,
            "正在完成登录…",
            "在浏览器里完成登录，然后回到这里。",
            modifier, dot,
            actionLabel = "打开登录页", onAction = onSignIn
        )
        ClaudeStatus.NOT_INSTALLED -> AgentSetupPrompt(
            AgentKind.CLAUDE,
            "找不到 Claude Code",
            "这台设备还没安装 claude 命令行。可以在设置里一键安装。",
            modifier, dot,
            actionLabel = "安装 Claude Code", onAction = onSetup,
            secondaryLabel = "重新检查", onSecondary = onRetry
        )
        ClaudeStatus.BRIDGE_OUTDATED -> AgentSetupPrompt(
            AgentKind.CLAUDE,
            "重启本地服务",
            error ?: "当前本地服务还跑不了 Claude Code。重启一下来加载 Claude。",
            modifier, dot,
            actionLabel = "重启服务", onAction = onRestartServer,
            secondaryLabel = "重新检查", onSecondary = onRetry
        )
        ClaudeStatus.BRIDGE_OFFLINE -> AgentSetupPrompt(
            AgentKind.CLAUDE,
            "本地服务离线",
            "Claude Code 依赖本地服务运行。启动后即可与 Claude 对话。",
            modifier, dot,
            actionLabel = "重试", onAction = onRetry,
            secondaryLabel = "服务日志", onSecondary = onServerLogs
        )
        ClaudeStatus.ERROR -> AgentSetupPrompt(
            AgentKind.CLAUDE,
            "无法检查 Claude Code",
            (error ?: "状态检查失败。") + " 你仍然可以发消息。",
            modifier, dot,
            actionLabel = "重新检查", onAction = onRetry
        )
        ClaudeStatus.READY -> Unit
    }
}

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
        ClaudeStatus.BRIDGE_OFFLINE -> "本地服务离线" to ("重试" to onRetry)
        else -> return
    }
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, state.dotColor.copy(alpha = 0.45f)),
        shadowElevation = 2.dp
    ) {
        Row(Modifier.padding(start = 12.dp, end = 8.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            AgentStatusDot(state.dotColor, null, size = 9.dp)
            Spacer(Modifier.width(10.dp))
            Text(
                text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            AgentActionPill(action.first, ClaudeAccent, action.second)
        }
    }
}

/** Above the input while a sent message waits for the claude process to boot. */
@Composable
fun ClaudeStartupNotice(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = ClaudeAccent.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, ClaudeAccent.copy(alpha = 0.3f))
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.CircularProgressIndicator(
                modifier = Modifier.padding(end = 10.dp).size(14.dp),
                strokeWidth = 2.dp,
                color = ClaudeAccent
            )
            androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    stringResource(R.string.claude_status_views_the_first_message_of_a_chat_starts),
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        }
    }
}
