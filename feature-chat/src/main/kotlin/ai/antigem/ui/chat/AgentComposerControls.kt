package ai.antigem.ui.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.AgentApproval
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.claude.ClaudePickerSheet
import ai.antigem.ui.claude.ControlChip
import ai.antigem.ui.claude.PickerOption
import ai.antigem.ui.components.AgyAccent
import ai.antigem.ui.components.ClaudeAccent
import ai.antigem.ui.components.CodexAccent
import ai.antigem.ui.components.OpenCodeAccent
import ai.antigem.ui.models.QuotaMeter

/**
 * Shared controls strip above the chat input bar for protocol-driven backends (e.g. ACP),
 * using the shared composer control styling:
 * ControlChip pills with semantic icons/colors + ClaudePickerSheet bottom pickers.
 */
@Composable
internal fun AgentControlsStrip(
    agent: AgentKind,
    state: AgentChatControls,
    quota: AgentQuotaStatus?,
    busy: Boolean,
    connectionError: String? = null,
    onConnect: () -> Unit,
    onRefreshQuota: () -> Unit,
    onCommand: (String) -> Unit,
    onSelect: (String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = agentAccentColor(agent)
    val uriHandler = LocalUriHandler.current
    var activeOption by remember { mutableStateOf<AgentControl?>(null) }
    var showCommands by remember { mutableStateOf(false) }
    var showQuota by remember { mutableStateOf(false) }
    var showInstallSheet by remember { mutableStateOf(false) }

    val missingExecutable = remember(connectionError) { extractMissingExecutable(connectionError) }
    val installGuide = remember(agent, missingExecutable) { acpInstallGuide(agent, missingExecutable) }

    val hasAnyChip = state.connection != AgentConnection.READY ||
        state.options.isNotEmpty() ||
        state.commands.isNotEmpty() ||
        quota != null
    if (!hasAnyChip) return

    Column(modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (state.connection) {
                AgentConnection.DISCONNECTED -> {
                    if (missingExecutable != null) {
                        ControlChip(
                            text = "未安装 ACP（$missingExecutable）",
                            icon = Icons.Outlined.Download,
                            color = AppColors.warning,
                            highlighted = true,
                            onClick = { showInstallSheet = true },
                        )
                    }
                    ControlChip(
                        text = "重新连接",
                        icon = Icons.Outlined.Refresh,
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

            val interactive = !busy && state.connection == AgentConnection.READY
            for (option in state.options) {
                val style = styleForControl(option, accent)
                ControlChip(
                    text = style.chipText,
                    icon = style.icon,
                    color = style.color,
                    highlighted = style.highlighted,
                    onClick = if (interactive) ({ activeOption = option }) else null,
                )
            }

            if (state.commands.isNotEmpty()) {
                ControlChip(
                    text = "命令",
                    icon = Icons.Outlined.Terminal,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    highlighted = false,
                    onClick = { showCommands = true },
                )
            }

            if (quota != null) {
                ControlChip(
                    text = "额度",
                    icon = Icons.Outlined.DataUsage,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    highlighted = false,
                    onClick = {
                        showQuota = true
                        onRefreshQuota()
                    },
                )
            }
        }
    }

    activeOption?.let { option ->
        val latest = state.options.firstOrNull { it.id == option.id } ?: option
        val style = styleForControl(latest, accent)
        ClaudePickerSheet(
            title = style.sheetTitle,
            detail = style.sheetDetail,
            onDismiss = { activeOption = null },
            agent = agent,
        ) {
            for (choice in latest.choices) {
                val choiceStyle = styleForChoice(latest, choice.id, choice.label, accent)
                PickerOption(
                    title = choiceStyle.title,
                    description = choiceStyle.description,
                    color = choiceStyle.color,
                    selected = choice.id == latest.selectedId,
                    icon = choiceStyle.icon,
                    onClick = {
                        activeOption = null
                        if (choice.id != latest.selectedId) onSelect(latest.id, choice.id)
                    },
                )
            }
        }
    }

    if (showCommands && state.commands.isNotEmpty()) {
        ClaudePickerSheet(
            title = "斜杠命令",
            detail = "选择后插入到输入框",
            onDismiss = { showCommands = false },
            agent = agent,
        ) {
            for (command in state.commands) {
                PickerOption(
                    title = command.label,
                    description = "",
                    color = accent,
                    selected = false,
                    icon = Icons.Outlined.Terminal,
                    onClick = {
                        showCommands = false
                        onCommand("/${command.id} ")
                    },
                )
            }
        }
    }

    if (showQuota && quota != null) {
        ClaudePickerSheet(
            title = "账号额度",
            detail = "当前账号的实时剩余额度",
            onDismiss = { showQuota = false },
            agent = agent,
        ) {
            if (quota.loading) {
                Text(
                    text = "正在查询额度…",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            quota.error?.let { err ->
                Text(
                    text = err,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            for (group in quota.groups) {
                Text(
                    text = group.label,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (window in group.windows) {
                        QuotaMeter(
                            QuotaWindowUi(
                                label = window.label,
                                remaining = window.remaining,
                                resetIso = window.resetIso,
                            )
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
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
                icon = Icons.Outlined.OpenInNew,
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
                icon = Icons.Outlined.Refresh,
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

private data class ControlChipStyle(
    val chipText: String,
    val icon: ImageVector,
    val color: Color,
    val highlighted: Boolean,
    val sheetTitle: String,
    val sheetDetail: String,
)

private data class ChoiceOptionStyle(
    val title: String,
    val description: String,
    val icon: ImageVector,
    val color: Color,
)

private fun agentAccentColor(agent: AgentKind): Color = when (agent) {
    AgentKind.AGY -> AgyAccent
    AgentKind.CLAUDE -> ClaudeAccent
    AgentKind.OPENCODE -> OpenCodeAccent
    AgentKind.CODEX -> CodexAccent
}

private fun isEffortControl(option: AgentControl): Boolean {
    val id = option.id.lowercase()
    val label = option.label.lowercase()
    return "effort" in id || "thinking" in id || "reasoning" in id ||
        "effort" in label || "thinking" in label || "reasoning" in label || "推理" in label
}

private fun isModeControl(option: AgentControl): Boolean {
    val id = option.id.lowercase()
    val label = option.label.lowercase()
    return "mode" in id || "permission" in id || "approval" in id ||
        "mode" in label || "模式" in label || "权限" in label
}

private fun localizedModeLabel(id: String, rawLabel: String): String {
    val lower = id.lowercase()
    val labelLower = rawLabel.lowercase()
    return when {
        lower == "plan" || labelLower == "plan" -> "计划模式"
        lower == "accept-edits" || lower == "acceptedits" || lower == "accept_edits" || labelLower == "accept edits" -> "自动编辑"
        lower == "auto" || lower == "full-access" || lower == "full_access" || labelLower == "auto" -> "自动执行"
        lower == "bypasspermissions" || lower == "bypass-permissions" || lower == "dangerously-skip-permissions" -> "跳过权限"
        lower == "default" || labelLower == "default" -> "默认模式"
        else -> rawLabel
    }
}

@Composable
private fun styleForControl(option: AgentControl, accent: Color): ControlChipStyle {
    val selected = option.choices.firstOrNull { it.id == option.selectedId }
    val rawSelectedLabel = selected?.label ?: option.label
    val selectedIdLower = (option.selectedId ?: "").lowercase()

    if (isEffortControl(option)) {
        val isHigh = selectedIdLower in setOf("high", "xhigh", "max", "ultra")
        return ControlChipStyle(
            chipText = "推理：$rawSelectedLabel",
            icon = Icons.Outlined.Psychology,
            color = accent,
            highlighted = isHigh,
            sheetTitle = "推理",
            sheetDetail = "控制模型回答前的推理深度",
        )
    }

    if (isModeControl(option)) {
        val label = localizedModeLabel(option.selectedId.orEmpty(), rawSelectedLabel)
        val isPlan = selectedIdLower == "plan" || rawSelectedLabel.equals("plan", ignoreCase = true)
        val isDanger = selectedIdLower in setOf("auto", "full-access", "full_access", "bypasspermissions", "bypass-permissions", "dangerously-skip-permissions")
        val icon = when {
            isPlan -> Icons.Outlined.Lightbulb
            isDanger -> Icons.Outlined.WarningAmber
            selectedIdLower.contains("edit") -> Icons.Outlined.AutoAwesome
            else -> Icons.Outlined.Shield
        }
        val color = when {
            isPlan -> AppColors.accentTeal
            isDanger -> AppColors.warning
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        return ControlChipStyle(
            chipText = label,
            icon = icon,
            color = color,
            highlighted = isPlan || isDanger,
            sheetTitle = "执行模式",
            sheetDetail = "控制智能体修改文件与执行命令的权限方式",
        )
    }

    return ControlChipStyle(
        chipText = rawSelectedLabel,
        icon = Icons.Outlined.Tune,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        highlighted = false,
        sheetTitle = option.label,
        sheetDetail = "调整当前会话配置",
    )
}

@Composable
private fun styleForChoice(
    option: AgentControl,
    choiceId: String,
    rawLabel: String,
    accent: Color,
): ChoiceOptionStyle {
    val lower = choiceId.lowercase()
    if (isEffortControl(option)) {
        val desc = when (lower) {
            "low", "minimal", "none" -> "简单任务快速作答。"
            "medium", "med" -> "均衡：常用选择。"
            "high" -> "难题上想得更久（更费额度）。"
            else -> "深度推理（更费额度）。"
        }
        return ChoiceOptionStyle(
            title = rawLabel,
            description = desc,
            icon = Icons.Outlined.Psychology,
            color = accent,
        )
    }

    if (isModeControl(option)) {
        val title = localizedModeLabel(choiceId, rawLabel)
        val isPlan = lower == "plan" || rawLabel.equals("plan", ignoreCase = true)
        val isDanger = lower in setOf("auto", "full-access", "full_access", "bypasspermissions", "bypass-permissions", "dangerously-skip-permissions")
        val desc = when {
            isPlan -> "仅分析与制定方案，不直接改动文件或执行命令。"
            lower.contains("edit") -> "自动接受文件修改，终端命令仍需确认。"
            isDanger -> "自动执行工具与命令，无需逐条审批。"
            lower == "default" -> "按默认安全规则，在关键操作前请求确认。"
            else -> ""
        }
        val icon = when {
            isPlan -> Icons.Outlined.Lightbulb
            isDanger -> Icons.Outlined.WarningAmber
            lower.contains("edit") -> Icons.Outlined.AutoAwesome
            else -> Icons.Outlined.Shield
        }
        val color = when {
            isPlan -> AppColors.accentTeal
            isDanger -> AppColors.warning
            else -> accent
        }
        return ChoiceOptionStyle(title = title, description = desc, icon = icon, color = color)
    }

    return ChoiceOptionStyle(
        title = rawLabel,
        description = "",
        icon = Icons.Outlined.Tune,
        color = accent,
    )
}

internal fun AgentApproval.toApprovalItem(agent: AgentKind, answer: (String, String?) -> Unit): ApprovalItem {
    val actions = choices.filterNot { it.id == denyId }
        .map { choice -> ApprovalChoice(choice.label) { answer(id, choice.id) } }
    return ApprovalItem(
        key = id,
        agent = agent,
        icon = Icons.Outlined.Shield,
        title = title,
        preview = preview,
        primary = actions.firstOrNull() ?: ApprovalChoice("取消") { answer(id, null) },
        secondary = actions.drop(1),
        denyLabel = choices.firstOrNull { it.id == denyId }?.label ?: "取消",
        onDeny = { answer(id, denyId) },
    )
}
