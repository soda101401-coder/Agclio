package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

import ai.antigem.ui.designsystem.DsButtonKind

import ai.antigem.ui.designsystem.DsButton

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
        modelCount = visibleProviders.filter { it.available }.sumOf { provider -> provider.models.count { it.isSelectable } },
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
                model.isSelectable && ai.antigem.ui.models.modelMatches(query, provider.id, model.id, model.label)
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
                        description = listOfNotNull(model.id.takeIf { it != model.label }, model.description).joinToString(" · "),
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
                ai.antigem.ui.models.ModelChoiceGroupLabel(stringResource(R.string.agent_control_profile), profiles.size, firstGroup)
            }
            items(profiles.size, key = { index -> "profile:${profiles[index].id}" }) { index ->
                val profile = profiles[index]
                val provider = providers.firstOrNull { it.id == profile.provider }
                val explicitModel = profile.model?.takeIf(String::isNotBlank)
                val modelId = explicitModel ?: activeModelId.takeIf { profile.provider == activeProviderId }
                val model = provider?.models?.firstOrNull { it.id == modelId }
                val unavailable = when {
                    provider?.available != true -> "Provider 暂不可用"
                    explicitModel == null && model == null -> stringResource(R.string.agent_control_select_provider_model)
                    model == null -> "模型未在当前目录中返回"
                    !model.isSelectable -> "模型不可选择"
                    else -> null
                }
                ai.antigem.ui.models.ModelChoiceRow(
                    title = profile.name,
                    description = listOfNotNull(profile.provider, explicitModel ?: "沿用当前模型", unavailable).joinToString(" · "),
                    index = index,
                    count = profiles.size,
                    selected = selection.profileId == profile.id,
                    onSelect = { choose { onSelectProfile(profile) } },
                    enabled = unavailable == null,
                    warning = unavailable != null,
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
            DsButton(text = "未确认送达 · 恢复到输入框", onClick = onRestore, enabled = canRestore, kind = DsButtonKind.TEXT)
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
    val nativeActions = actions.map { action ->
        ai.antigem.ui.agents.ApprovalChoice(action.label) { onAction(action) } to
            if (action.behavior == "deny") ai.antigem.ui.designsystem.DsButtonKind.DANGER
            else ai.antigem.ui.designsystem.DsButtonKind.PRIMARY
    }
    return ai.antigem.ui.agents.ApprovalItem(
        key = "$serverId:$key",
        agent = agent,
        icon = DsRoundedIcons.Security,
        title = request.optString("title").ifBlank { request.optString("name", "Paseo 权限请求") },
        reason = request.optString("description").takeIf { it.isNotBlank() },
        // nativeActions owns the entire visible action set; no synthetic approval/deny buttons.
        primary = nativeActions.firstOrNull()?.first ?: ai.antigem.ui.agents.ApprovalChoice("") {},
        nativeActions = nativeActions,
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
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun dismissThen(action: () -> Unit) {
        if (expanded && pendingAction == null) {
            pendingAction = action
            expanded = false
        }
    }
    Box {
        DsIconButton(
            icon = DsRoundedIcons.MoreHorizontal,
            label = stringResource(R.string.paseo_composer_more_actions),
            onClick = { if (pendingAction == null) expanded = true },
            modifier = Modifier.size(36.dp),
            iconSize = DsRoundedIcons.popoverSize
        )
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            fitContent = true,
            preferAbove = true,
            onClosed = {
                val action = pendingAction
                pendingAction = null
                action?.invoke()
            }
        ) {
            onToggleCompletedSteps?.let { toggle ->
                DsActionItem(
                    text = { Text(stringResource(if (foldCompletedSteps) R.string.paseo_composer_show_steps else R.string.paseo_composer_fold_steps)) },
                    onClick = { dismissThen(toggle) }
                )
            }
            onDelegate?.let { action ->
                DsActionItem(text = { Text(stringResource(R.string.paseo_composer_delegate)) }, onClick = { dismissThen(action) })
            }
            if (usage != null) {
                val label = usage.contextFraction?.let {
                    stringResource(R.string.paseo_composer_context_percent, (it * 100).toInt())
                } ?: stringResource(R.string.reply_usage_tokens)
                DsActionItem(text = { Text(label) }, onClick = { dismissThen(onUsage) })
            }
            if (activeTurnBehavior != null) {
                listOf(
                    "steer" to R.string.paseo_composer_steer,
                    "interrupt" to R.string.paseo_composer_interrupt
                ).forEach { (id, label) ->
                    DsActionItem(
                        text = { Text(stringResource(label)) },
                        selected = activeTurnBehavior == id,
                        onClick = { dismissThen { onTurnBehavior(id) } }
                    )
                }
            }
        }
    }
}
