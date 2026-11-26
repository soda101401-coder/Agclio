package ai.antigem.ui.chat

import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoAgentSettings
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoSelectionState
import ai.antigem.data.agent.paseo.PaseoSubmission
import ai.antigem.data.agent.paseo.PaseoChatUsage
import ai.antigem.domain.model.Conversation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

enum class PaseoPickerSection(val label: String) {
    MODEL("模型"), THINKING("推理强度"), APPROVAL("工具审批")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PaseoModelSelectorSheet(
    providers: List<PaseoProvider>,
    profiles: List<PaseoAgentProfile>,
    selection: PaseoSelectionState,
    activeProviderId: String?,
    activeModelId: String?,
    draft: Boolean,
    initialSection: PaseoPickerSection = PaseoPickerSection.MODEL,
    onSelectProviderModel: (String, String) -> Unit,
    onSelectMode: (String) -> Unit,
    onSelectThinking: (String) -> Unit,
    onSelectProfile: (PaseoAgentProfile) -> Unit,
    onRefreshProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    var section by remember(initialSection) { mutableStateOf(initialSection) }
    val activeModeId = selection.modeId.takeIf { selection.provider == activeProviderId }
    val activeThinkingId = selection.thinkingOptionId.takeIf {
        selection.provider == activeProviderId && selection.model == activeModelId
    }
    val activeProvider = providers.firstOrNull { it.id == activeProviderId }
    val activeModel = activeProvider?.models?.firstOrNull { it.id == activeModelId }
    val thinkingOptions = activeModel?.thinkingOptions.orEmpty()
    val modes = activeProvider?.modes.orEmpty()
    var browseId by remember(activeProviderId) { mutableStateOf(activeProviderId) }
    val visibleProviders = if (draft) providers else listOfNotNull(activeProvider)
    val browseProvider = visibleProviders.firstOrNull { it.id == browseId }
        ?: visibleProviders.firstOrNull { it.available }
        ?: visibleProviders.firstOrNull()
    var query by remember(browseProvider?.id) { mutableStateOf("") }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Paseo 聊天设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DsIconButton(
                        icon = Icons.Outlined.Refresh,
                        label = "刷新模型",
                        onClick = onRefreshProviders
                    )
                    DsIconButton(
                        icon = Icons.Outlined.Settings,
                        label = "Paseo 设置",
                        onClick = { onDismiss(); onOpenSettings() }
                    )
                }
            }
            ai.antigem.ui.designsystem.DsSlidingSelector(
                options = remember {
                    PaseoPickerSection.entries.map { item ->
                        ai.antigem.ui.designsystem.DsSegmentOption(value = item, label = item.label)
                    }
                },
                selected = section,
                onSelect = { section = it },
                equalWidth = true,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(4.dp),
                itemSpacing = 2.dp,
                itemContentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                minItemHeight = 38.dp
            )
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (section) {
                    PaseoPickerSection.MODEL -> {
                        if (draft && visibleProviders.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                visibleProviders.forEach { provider ->
                                    DsPresetChip(
                                        label = provider.id,
                                        selected = provider.id == browseProvider?.id,
                                        onClick = { browseId = provider.id }
                                    )
                                }
                            }
                        }
                        val models = browseProvider?.models.orEmpty()
                        if (browseProvider?.available != true || models.isEmpty()) {
                            val state = when (browseProvider?.status) {
                                "loading" -> "Paseo 正在探测此 Provider。"
                                "disabled" -> "此 Provider 已在 Paseo 中禁用。"
                                "unavailable" -> "当前 Daemon 无法启动此 Provider，请查看 Paseo 设置里的诊断。"
                                "error" -> "Paseo 获取此 Provider 的模型失败。"
                                else -> "Paseo 暂未返回可选模型，可刷新重试。"
                            }
                            DsHintBanner(
                                text = browseProvider?.error ?: state,
                                tone = if (browseProvider?.error != null || browseProvider?.status == "error") DsStatusTone.DANGER else DsStatusTone.NEUTRAL
                            )
                        } else {
                            if (models.size > 5) {
                                DsSearchField(
                                    value = query,
                                    onValueChange = { query = it },
                                    placeholder = "搜索模型",
                                    clearDescription = "清除",
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            val search = query.trim()
                            val filtered = models.filter { it.label.contains(search, true) || it.id.contains(search, true) }
                            if (filtered.isEmpty()) {
                                DsEmptyState(icon = Icons.Outlined.SmartToy, title = "没有匹配的模型。")
                            }
                            filtered.forEach { model ->
                                val selected = browseProvider.id == activeProviderId && model.id == activeModelId
                                ai.antigem.ui.claude.PickerOption(
                                    title = model.label,
                                    description = model.id.takeIf { it != model.label }.orEmpty(),
                                    color = MaterialTheme.colorScheme.primary,
                                    selected = selected,
                                    icon = Icons.Outlined.SmartToy,
                                    onClick = { onSelectProviderModel(browseProvider.id, model.id) }
                                )
                            }
                        }
                        if (draft && profiles.isNotEmpty()) {
                            DsHairlineDivider()
                            Text("Agent Profile", style = MaterialTheme.typography.labelLarge)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                profiles.forEach { profile ->
                                    DsPresetChip(
                                        label = profile.name,
                                        selected = selection.profileId == profile.id,
                                        onClick = { onSelectProfile(profile) }
                                    )
                                }
                            }
                        }
                    }
                    PaseoPickerSection.THINKING -> {
                        if (thinkingOptions.isEmpty()) {
                            DsEmptyState(
                                icon = Icons.Outlined.Psychology,
                                title = if (activeModel == null) "请先选择模型。" else "此模型没有可选的推理强度。"
                            )
                        }
                        thinkingOptions.forEach { option ->
                            ai.antigem.ui.claude.PickerOption(
                                title = option.label, description = option.description.orEmpty(),
                                color = MaterialTheme.colorScheme.primary,
                                selected = option.id == (activeThinkingId ?: activeModel?.defaultThinkingOptionId),
                                icon = Icons.Outlined.Psychology,
                                onClick = { onSelectThinking(option.id) }
                            )
                        }
                    }
                    PaseoPickerSection.APPROVAL -> {
                        if (modes.isEmpty()) {
                            DsEmptyState(icon = Icons.Outlined.Shield, title = "当前 Provider 未返回可选的工具审批模式。")
                        }
                        modes.forEach { mode ->
                            ai.antigem.ui.claude.PickerOption(
                                title = mode.label, description = mode.description.orEmpty(),
                                color = MaterialTheme.colorScheme.primary,
                                selected = mode.id == (activeModeId ?: activeProvider?.defaultModeId),
                                icon = Icons.Outlined.Shield,
                                onClick = { onSelectMode(mode.id) }
                            )
                        }
                    }
                }
            }
            DsButton(
                text = "完成",
                onClick = onDismiss,
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.align(Alignment.End).padding(bottom = 8.dp)
            )
        }
    }
}

@Composable
internal fun PaseoSubmissionStatus(submission: PaseoSubmission, canRestore: Boolean, onRestore: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.End) {
        if (submission.failed) {
            DsButton(
                text = "未确认送达 · 恢复到输入框",
                onClick = onRestore,
                kind = DsButtonKind.TEXT,
                enabled = canRestore
            )
        } else {
            DsStatusPill(
                label = if (submission.accepted) "已提交 · 正在同步" else "发送中…",
                tone = DsStatusTone.NEUTRAL
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PaseoPermissionCard(
    permission: ai.antigem.data.agent.paseo.PaseoPermission,
    onAction: (ai.antigem.data.agent.paseo.PaseoPermissionAction) -> Unit
) {
    DsGroupedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(permission.request.optString("title").ifBlank { permission.request.optString("name", "Paseo 权限请求") },
                fontWeight = FontWeight.SemiBold)
            val description = permission.request.optString("description")
            if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                permission.actions.forEach { action ->
                    DsButton(
                        text = action.label,
                        onClick = { onAction(action) },
                        kind = DsButtonKind.SECONDARY
                    )
                }
            }
        }
    }
}

@Composable
internal fun PaseoComposerControls(
    modelPicker: @Composable () -> Unit,
    provider: PaseoProvider?,
    modelId: String,
    selection: PaseoSelectionState,
    onThinking: () -> Unit,
    onApproval: () -> Unit
) {
    val model = provider?.models?.firstOrNull { it.id == modelId }
    val thinkingId = selection.thinkingOptionId.takeIf { selection.provider == provider?.id && selection.model == modelId }
        ?: model?.defaultThinkingOptionId
    val modeId = selection.modeId.takeIf { selection.provider == provider?.id } ?: provider?.defaultModeId
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f)) { modelPicker() }
        if (!provider?.modes.isNullOrEmpty()) {
            val label = provider.modes.firstOrNull { it.id == modeId }?.label ?: "审批"
            ai.antigem.ui.claude.ControlChip(label, icon = Icons.Outlined.Shield,
                modifier = Modifier.widthIn(max = 110.dp), onClick = onApproval)
        }
        if (model?.thinkingOptions?.isNotEmpty() == true) {
            val label = model.thinkingOptions.firstOrNull { it.id == thinkingId }?.label ?: "推理"
            ai.antigem.ui.claude.ControlChip(label, icon = Icons.Outlined.Psychology,
                modifier = Modifier.widthIn(max = 88.dp), onClick = onThinking)
        }
    }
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
        DsIconButton(
            icon = Icons.Outlined.MoreHoriz,
            label = "更多聊天操作",
            onClick = { expanded = true },
            modifier = Modifier.size(36.dp)
        )
        DsAnchoredPopup(expanded = expanded, onDismissRequest = { expanded = false }) {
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
    DsConfirmDialog(
        title = "上下文和 Token 用量",
        confirmLabel = "确定",
        dismissLabel = "关闭",
        onConfirm = onDismiss,
        onDismiss = onDismiss
    ) {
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
}
