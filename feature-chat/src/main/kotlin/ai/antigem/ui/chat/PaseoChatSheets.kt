package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsActionItem

import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoSelectionState
import ai.antigem.data.agent.paseo.PaseoSubmission
import ai.antigem.data.agent.paseo.PaseoChatUsage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Paseo contributes its own provider/model/profile data to the common model list. */
@Composable
fun PaseoModelSelectorSheet(
    providers: List<PaseoProvider>,
    profiles: List<PaseoAgentProfile>,
    selection: PaseoSelectionState,
    activeProviderId: String?,
    activeModelId: String?,
    draft: Boolean,
    onSelectProviderModel: (String, String) -> Unit,
    onSelectProfile: (PaseoAgentProfile) -> Unit,
    onRefreshProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val visibleProviders = if (draft) providers else providers.filter { it.id == activeProviderId }
    ai.antigem.ui.models.ModelChoiceSheet(
        onDismiss = onDismiss,
        refreshing = false,
        onRefresh = onRefreshProviders,
        modelCount = visibleProviders.sumOf { it.models.size },
        actions = {
            ai.antigem.ui.designsystem.DsIconButton(
                icon = DsRoundedIcons.Settings,
                label = "Paseo 设置",
                onClick = { onDismiss(); onOpenSettings() }
            )
        }
    ) { query, noMatches, choose ->
        var first = true
        visibleProviders.forEach { provider ->
            val models = provider.models.filter { model ->
                ai.antigem.ui.models.modelMatches(query, provider.id, model.id, model.label)
            }
            if (models.isNotEmpty() && provider.available) {
                val firstGroup = first
                first = false
                item("provider:${provider.id}") {
                    ai.antigem.ui.models.ModelChoiceGroupLabel(provider.id, models.size, firstGroup)
                }
                items(models.size, key = { index -> "model:${provider.id}/${models[index].id}" }) { index ->
                    val model = models[index]
                    ai.antigem.ui.models.ModelChoiceRow(
                        title = model.label,
                        description = model.id.takeIf { it != model.label }.orEmpty(),
                        index = index,
                        count = models.size,
                        selected = provider.id == activeProviderId && model.id == activeModelId,
                        onSelect = { choose { onSelectProviderModel(provider.id, model.id) } }
                    )
                }
            } else if (query.isEmpty() && (!provider.available || models.isEmpty())) {
                val firstGroup = first
                first = false
                item("unavailable:${provider.id}") {
                    ai.antigem.ui.models.ModelChoiceGroupLabel(provider.id, 0, firstGroup)
                    val message = provider.error ?: when (provider.status) {
                        "loading" -> "Paseo 正在探测此 Provider。"
                        "disabled" -> "此 Provider 已停用。"
                        "unavailable" -> "当前 Daemon 无法启动此 Provider。"
                        "error" -> "Paseo 获取模型失败。"
                        else -> "暂未返回可选模型，可刷新重试。"
                    }
                    ai.antigem.ui.models.ModelChoiceMessage(message, error = provider.status == "error")
                }
            }
        }
        if (draft && query.isEmpty() && profiles.isNotEmpty()) {
            val firstGroup = first
            first = false
            item("profiles") {
                ai.antigem.ui.models.ModelChoiceGroupLabel("Agent Profile", profiles.size, firstGroup)
            }
            items(profiles.size, key = { index -> "profile:${profiles[index].id}" }) { index ->
                val profile = profiles[index]
                ai.antigem.ui.models.ModelChoiceRow(
                    title = profile.name,
                    description = listOfNotNull(profile.provider, profile.model).joinToString(" · "),
                    index = index,
                    count = profiles.size,
                    selected = selection.profileId == profile.id,
                    onSelect = { choose { onSelectProfile(profile) } },
                    leading = { Icon(DsRoundedIcons.Agent, contentDescription = null) }
                )
            }
        }
        if (first) item("empty") {
            ai.antigem.ui.models.ModelChoiceMessage(if (query.isNotEmpty()) noMatches else "暂无可用模型，可刷新或检查 Paseo 连接。")
        }
    }
}

@Composable
internal fun PaseoSubmissionStatus(submission: PaseoSubmission, canRestore: Boolean, onRestore: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.End) {
        if (submission.failed) {
            TextButton(onClick = onRestore, enabled = canRestore) { Text("未确认送达 · 恢复到输入框") }
        } else {
            Text(
                if (submission.accepted) "已提交 · 正在同步" else "发送中…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

internal fun ai.antigem.data.agent.paseo.PaseoPermission.toApprovalItem(
    agent: ai.antigem.domain.model.AgentKind,
    onAction: (ai.antigem.data.agent.paseo.PaseoPermissionAction) -> Unit,
): ai.antigem.ui.agents.ApprovalItem {
    val primaryChoice = actions.firstOrNull()?.let { action ->
        ai.antigem.ui.agents.ApprovalChoice(action.label) { onAction(action) }
    } ?: ai.antigem.ui.agents.ApprovalChoice("允许") {}
    val secondaryChoices = actions.drop(1).map { action ->
        ai.antigem.ui.agents.ApprovalChoice(action.label) { onAction(action) }
    }
    return ai.antigem.ui.agents.ApprovalItem(
        key = "$serverId:$key",
        agent = agent,
        icon = DsRoundedIcons.Security,
        title = request.optString("title").ifBlank { request.optString("name", "Paseo 权限请求") },
        reason = request.optString("description").takeIf { it.isNotBlank() },
        primary = primaryChoice,
        secondary = secondaryChoices,
        onDeny = {},
    )
}

@Composable
internal fun PaseoComposerActions(
    foldCompletedSteps: Boolean,
    onToggleCompletedSteps: (() -> Unit)?,
    onDelegate: (() -> Unit)?,
    activeTurnBehavior: String?,
    onTurnBehavior: (String) -> Unit,
    usage: PaseoChatUsage?,
    onUsage: () -> Unit
) {
    if (onToggleCompletedSteps == null && onDelegate == null && activeTurnBehavior == null && usage == null) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(36.dp)) {
            Icon(DsRoundedIcons.MoreHorizontal, contentDescription = "更多聊天操作")
        }
        DsAnchoredPopup(expanded, onDismissRequest = { expanded = false }) {
            onToggleCompletedSteps?.let { toggle ->
                DsActionItem(
                    text = { Text(if (foldCompletedSteps) "显示所有工具步骤" else "折叠已完成的工具步骤") },
                    onClick = { expanded = false; toggle() }
                )
            }
            onDelegate?.let { action ->
                DsActionItem(text = { Text("委派任务") }, onClick = { expanded = false; action() })
            }
            if (usage != null) {
                val label = usage.contextFraction?.let { "上下文 ${(it * 100).toInt()}%" } ?: "Token 用量"
                DsActionItem(text = { Text(label) }, onClick = { expanded = false; onUsage() })
            }
            if (activeTurnBehavior != null) {
                listOf("steer" to "补充当前任务", "interrupt" to "中断后发送").forEach { (id, label) ->
                    DsActionItem(
                        text = { Text(label) },
                        selected = activeTurnBehavior == id,
                        onClick = { expanded = false; onTurnBehavior(id) }
                    )
                }
            }
        }
    }
}

@Composable
internal fun PaseoUsageDialog(usage: PaseoChatUsage, onDismiss: () -> Unit) {
    val format = remember { java.text.NumberFormat.getIntegerInstance() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("上下文和 Token 用量") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                usage.contextFraction?.let { fraction ->
                    ai.antigem.ui.claude.UsageBar("上下文窗口", fraction, null)
                }
                listOf(
                    "上下文已用" to usage.contextUsed,
                    "上下文容量" to usage.contextMax,
                    "输入 Token" to usage.input,
                    "输出 Token" to usage.output,
                    "缓存读取 Token" to usage.cacheRead
                ).forEach { (label, value) ->
                    if (value != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(label)
                            Text(format.format(value))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}
