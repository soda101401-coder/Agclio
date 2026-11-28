package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.AgentApproval
import ai.antigem.data.agent.AgentConnection
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.claude.ClaudePickerSheet
import ai.antigem.ui.claude.ControlChip
import ai.antigem.ui.claude.PickerOption

/** Connection recovery only; model/session options belong to the shared composer model card. */
@Composable
internal fun AgentConnectionStrip(
    agent: AgentKind,
    connection: AgentConnection,
    connectionError: String? = null,
    onConnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val uriHandler = LocalUriHandler.current
    var showInstallSheet by remember { mutableStateOf(false) }
    val missingExecutable = remember(connectionError) { extractMissingExecutable(connectionError) }
    val installGuide = remember(agent, missingExecutable) { acpInstallGuide(agent, missingExecutable) }
    if (connection == AgentConnection.READY) return
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (connection) {
            AgentConnection.DISCONNECTED -> {
                if (missingExecutable != null) {
                    ControlChip(
                        text = "未安装 ACP（$missingExecutable）",
                        icon = DsRoundedIcons.Download,
                        color = AppColors.warning,
                        highlighted = true,
                        onClick = { showInstallSheet = true },
                    )
                }
                ControlChip(
                    text = "重新连接",
                    icon = DsRoundedIcons.Refresh,
                    color = if (missingExecutable != null) MaterialTheme.colorScheme.onSurfaceVariant else AppColors.warning,
                    highlighted = missingExecutable == null,
                    onClick = onConnect,
                )
            }
            AgentConnection.CONNECTING -> ControlChip(
                text = "连接中…",
                icon = Icons.Outlined.Sync,
                color = accent,
                highlighted = false,
            )
            AgentConnection.READY -> Unit
        }
    }

    if (showInstallSheet) {
        ClaudePickerSheet(
            title = "未找到 ACP 服务",
            detail = "本机 Termux 环境未检测到 ${missingExecutable ?: installGuide.binary}，需先单独安装后再连接",
            onDismiss = { showInstallSheet = false },
            agent = agent,
        ) {
            PickerOption(
                title = installGuide.title,
                description = installGuide.description,
                color = accent,
                selected = false,
                icon = DsRoundedIcons.External,
                onClick = {
                    showInstallSheet = false
                    runCatching { uriHandler.openUri(installGuide.url) }
                },
            )
            PickerOption(
                title = "重新检测并连接",
                description = "安装完成后点击立即重试连接 ACP 服务。",
                color = AppColors.warning,
                selected = false,
                icon = DsRoundedIcons.Refresh,
                onClick = {
                    showInstallSheet = false
                    onConnect()
                },
            )
        }
    }
}

private data class AcpInstallGuide(
    val binary: String,
    val title: String,
    val description: String,
    val url: String,
)

private fun extractMissingExecutable(error: String?): String? {
    if (error.isNullOrBlank()) return null
    val marker = "Executable not found:"
    val idx = error.indexOf(marker, ignoreCase = true)
    if (idx >= 0) {
        return error.substring(idx + marker.length).trim().lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotBlank() }
    }
    val accessMarker = "Executable not accessible:"
    val idx2 = error.indexOf(accessMarker, ignoreCase = true)
    if (idx2 >= 0) {
        return error.substring(idx2 + accessMarker.length).trim().substringAfterLast('/').takeIf { it.isNotBlank() }
    }
    return null
}

private fun acpInstallGuide(agent: AgentKind, missingBinary: String?): AcpInstallGuide {
    val bin = (missingBinary ?: "").lowercase()
    return when {
        bin.contains("codex") || agent == AgentKind.CODEX -> AcpInstallGuide(
            binary = "codex-acp",
            title = "下载 / 安装 Codex ACP 适配器",
            description = "打开官方仓库获取 codex-acp 安装方式（https://github.com/zed-industries/codex-acp）",
            url = "https://github.com/zed-industries/codex-acp",
        )
        bin.contains("opencode") || agent == AgentKind.OPENCODE -> AcpInstallGuide(
            binary = "opencode",
            title = "下载 / 安装 OpenCode CLI",
            description = "打开官方文档安装 opencode 并确保位于 Termux PATH 中（https://opencode.ai/docs/cli/）",
            url = "https://opencode.ai/docs/cli/",
        )
        bin.contains("agy") || agent == AgentKind.AGY -> AcpInstallGuide(
            binary = "agy",
            title = "获取 Antigravity CLI",
            description = "可在「设置 → Antigravity CLI」安装，或查看官方文档（https://antigravity.google）",
            url = "https://antigravity.google",
        )
        else -> AcpInstallGuide(
            binary = missingBinary ?: "acp",
            title = "查看 ACP 官方目录与安装说明",
            description = "打开 Agent Client Protocol 官网查找对应 ACP 适配器（https://agentclientprotocol.com）",
            url = "https://agentclientprotocol.com",
        )
    }
}

internal fun AgentApproval.toApprovalItem(agent: AgentKind, answer: (String, String?) -> Unit): ApprovalItem {
    val actions = choices.filterNot { it.id == denyId }
        .map { choice -> ApprovalChoice(choice.label) { answer(id, choice.id) } }
    return ApprovalItem(
        key = id,
        agent = agent,
        icon = DsRoundedIcons.Security,
        title = title,
        preview = preview,
        primary = actions.firstOrNull() ?: ApprovalChoice("取消") { answer(id, null) },
        secondary = actions.drop(1),
        denyLabel = choices.firstOrNull { it.id == denyId }?.label ?: "取消",
        onDeny = { answer(id, denyId) },
    )
}
